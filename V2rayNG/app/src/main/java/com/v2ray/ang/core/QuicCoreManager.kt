package com.v2ray.ang.core

import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Owns the one QUIC-family sidecar process the daemon's selected profile needs: a sing-box client
 * for TUIC v5 / NaiveProxy, or the official shadowquic client for ShadowQUIC.
 *
 * The client opens a SOCKS5 listener on the loopback and Xray dials it as an ordinary SOCKS
 * outbound. This manager adds only what a phone needs and a desktop does not: a protected socket
 * (see [SidecarProtectServer]) so the client's own calls are not routed back into the VPN it feeds,
 * and a private session directory so its configuration and credentials never touch a command line.
 */
object QuicCoreManager {

    private const val SESSION_ENV = "OMNI_QUIC_SESSION"
    private const val IDENTITY_ENV = "OMNI_QUIC_IDENTITY"
    private const val READY_POLL_MS = 250L
    private const val EXIT_WAIT_MS = 2_000L
    private const val EXIT_POLL_MS = 50L
    internal const val PORT_CHECK_WAIT_MS = 5_000L
    private const val PORT_FREE_WAIT_MS = 3_000L

    private val lifecycle = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "QuicLifecycle").apply { isDaemon = true }
    }

    @Volatile
    private var session: Session? = null

    /**
     * Why the last session ended, in its own redacted words: the engine, its
     * exit code when it had one, and the last lines it printed. A bare
     * "the client stopped" told the user nothing about which stage died;
     * this is what the start-failure message carries instead.
     */
    @Volatile
    private var lastExit: String? = null

    fun lastExitSummary(): String? = lastExit

    /** True from the accepted start until that session exits or is superseded, including warm-up. */
    val isRunning: Boolean get() = session != null

    val currentPort: Int? get() = session?.core?.port

    val currentIdentity: String? get() = session?.core?.identity

    internal fun binary(context: Context, engine: QuicCore.Engine): File =
        File(context.applicationInfo.nativeLibraryDir, engine.binaryName)

    fun isSupported(context: Context, engine: QuicCore.Engine): Boolean = binary(context, engine).canExecute()

    internal sealed interface PortCheck {
        data object Free : PortCheck
        data object Taken : PortCheck
        data class Unchecked(val cause: Exception? = null) : PortCheck
    }

    /**
     * Checks the loopback port before Xray starts and can send traffic to it. The bounded wait is
     * leak prevention: an unrelated listener must never receive the profile's traffic.
     */
    internal fun checkSessionPort(port: Int, timeoutMs: Long = PORT_CHECK_WAIT_MS): PortCheck {
        val check = FutureTask(Callable { if (portFree(port)) PortCheck.Free else PortCheck.Taken })
        lifecycle.execute(check)
        return try {
            check.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            check.cancel(true)
            PortCheck.Unchecked(e)
        } catch (e: Exception) {
            PortCheck.Unchecked(e)
        }
    }

    internal fun portFree(port: Int): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(AppConfig.LOOPBACK, port))
            true
        }
    } catch (_: Exception) {
        false
    }

    /** A session whose loopback ports are settled, with the Xray config that dials them. */
    internal data class PreparedSession(val core: QuicCore, val content: String)

    /**
     * Settles the session's loopback ports before Xray starts, in the order a
     * multi-engine client has to: the previous session's teardown is already
     * queued ahead of this on the lifecycle executor, orphaned sidecars of
     * earlier sessions are reaped, the ports are given a bounded wait to
     * actually free, and only then is the preferred port judged. When
     * something foreign still holds it, a free alternate base is chosen and
     * the one matching Xray SOCKS outbound is rewritten to it, so a stale
     * listener can never receive this profile's traffic and never blocks
     * every later engine with "port already in use". Null when no honest
     * port could be settled.
     */
    internal fun prepareSession(
        context: Context,
        core: QuicCore,
        content: String,
        reservedPorts: Set<Int> = emptySet(),
    ): PreparedSession? {
        val appContext = context.applicationContext
        val task = FutureTask(Callable<PreparedSession?> {
            reapStale(appContext)
            if (awaitPortsFree(core.sessionPorts, PORT_FREE_WAIT_MS) &&
                core.sessionPorts.none { it in reservedPorts } &&
                core.sessionPorts.none { AetherDependency.inboundListensOn(content, it) }
            ) {
                return@Callable PreparedSession(core, content)
            }
            val replacement = findReplacement(core, content, reservedPorts)
                ?: return@Callable null
            val rewritten = withQuicPort(content, core.port, replacement)
                ?: return@Callable null
            LogUtil.w(
                AppConfig.TAG,
                "QUIC: loopback port ${core.port} unavailable; using app-owned port $replacement",
            )
            PreparedSession(core.copy(port = replacement), rewritten)
        })
        lifecycle.execute(task)
        return try {
            task.get(PORT_CHECK_WAIT_MS + EXIT_WAIT_MS * 3, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            task.cancel(true)
            LogUtil.w(AppConfig.TAG, "QUIC: session preflight did not complete", e)
            null
        }
    }

    /** Bounded wait for [ports] to free after a teardown/reap; true when all are free. */
    internal fun awaitPortsFree(ports: List<Int>, timeoutMs: Long): Boolean =
        awaitUntil(timeoutMs) { ports.all { portFree(it) } }

    private fun findReplacement(core: QuicCore, content: String, reservedPorts: Set<Int>): Int? {
        fun usable(base: Int): Boolean {
            if (base !in 1024..65532 || base == core.port) return false
            val ports = core.copy(port = base).sessionPorts
            return ports.none { it in reservedPorts } &&
                ports.none { AetherDependency.inboundListensOn(content, it) } &&
                ports.all { portFree(it) }
        }
        // Preferred neighbourhood first, then an ephemeral base: the same
        // shape as a port picker that scans a span before asking the OS.
        var candidate = core.port + 4
        while (candidate < core.port + 204) {
            if (usable(candidate)) return candidate
            candidate += 4
        }
        repeat(64) {
            val random = runCatching { Utils.findRandomFreePort() }.getOrNull() ?: return@repeat
            if (usable(random)) return random
        }
        return null
    }

    /** Rewrites exactly one loopback SOCKS outbound; null when the JSON is ambiguous. */
    internal fun withQuicPort(content: String, oldPort: Int, newPort: Int): String? = try {
        val root = JsonParser.parseString(content).takeIf { it.isJsonObject }?.asJsonObject
            ?: return null
        val outbounds = root.get("outbounds")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return null
        val matches = outbounds.mapNotNull { element ->
            val outbound = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            if (outbound.get("protocol")?.asString != "socks") return@mapNotNull null
            val settings = outbound.get("settings")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return@mapNotNull null
            if (settings.get("address")?.asString != AppConfig.LOOPBACK ||
                settings.get("port")?.asInt != oldPort
            ) {
                return@mapNotNull null
            }
            settings
        }
        if (matches.size != 1) return null
        matches.single().addProperty("port", newPort)
        JsonUtil.toJson(root)
    } catch (_: Exception) {
        null
    }

    /** Starts [core] after Xray is up. In VPN mode [protect] is CoreVpnService.vpnProtect. */
    @Synchronized
    fun start(context: Context, core: QuicCore, protect: ((Int) -> Boolean)?, onExit: () -> Unit) {
        stop()
        val next = Session(context.applicationContext, core, onExit)
        session = next
        lifecycle.execute { open(next, protect) }
    }

    /** Stops the session and prevents its later exit from being reported as an unexpected failure. */
    @Synchronized
    fun stop() {
        val current = session ?: return
        current.stopRequested.set(true)
        session = null
        lifecycle.execute { finish(current, notifyExit = false) }
    }

    internal fun protectionDiagnostics(): String {
        val bridge = session?.protectServer ?: return "protection=not-required-or-unavailable"
        return "protect_requests=${bridge.requests.get()} protect_failures=${bridge.failures.get()}"
    }

    /**
     * The live session's own last words (redacted), for a readiness timeout
     * while the process is still retrying: the generic timeout line hid
     * the real session reason (auth, TLS, cipher negotiation) behind the
     * proof probe's symptom. Protect failures ride along for the same
     * reason — they are otherwise silent.
     */
    internal fun sessionSummary(): String? {
        val current = session ?: return null
        val lines = current.recentLines().takeLast(2)
        val bridge = current.protectServer
        val protectNote = if (bridge != null && bridge.failures.get() > 0) {
            "socket protection failed ${bridge.failures.get()} of ${bridge.requests.get()} times"
        } else {
            null
        }
        if (lines.isEmpty() && protectNote == null) return null
        return buildString {
            append(current.core.engine.name.lowercase())
            lines.forEach { append(" — ").append(it) }
            protectNote?.let { append(" — ").append(it) }
        }.take(400)
    }

    private fun owns(target: Session): Boolean = session === target && !target.stopRequested.get()

    private fun open(target: Session, protect: ((Int) -> Boolean)?) {
        try {
            if (!owns(target)) return
            reapStale(target.context)
            val directory = sessionDirectory(target)
            target.directory = directory

            if (target.core.engine == QuicCore.Engine.NAIVE) {
                target.naiveBridge = NaiveTcpBridge(target.context, target.core.profile.server.orEmpty(),
                    target.core.profile.serverPort!!.toInt(), protect) {
                    LogUtil.w(AppConfig.TAG, "NaiveProxy: protected relay connection failed")
                }
            } else if (protect != null && target.core.engine == QuicCore.Engine.SING_BOX) {
                // Match the abstract namespace used by the working MasterDNS protection bridge.
                target.protectServer = SidecarProtectServer("omni-quic-${target.id}", protect) { error ->
                    LogUtil.w(AppConfig.TAG, "QUIC: protect server request failed", error)
                }
            }

            val configFile = File(directory, target.core.engine.configName)
            configFile.writeText(target.core.configText(target.protectServer?.configPath, target.naiveBridge?.port ?: target.core.port + 1))
            Os.chmod(configFile.absolutePath, OsConstants.S_IRUSR or OsConstants.S_IWUSR)

            val process = ProcessBuilder(processArguments(target, configFile)).apply {
                directory(directory)
                redirectErrorStream(true)
                environment().apply {
                    put(SESSION_ENV, "1")
                    put(IDENTITY_ENV, target.core.identity)
                    put("HOME", directory.absolutePath)
                    put("TMPDIR", target.context.cacheDir.absolutePath)
                    putAll(target.core.environment(configFile.absolutePath, directory.absolutePath))
                }
            }.start()
            runCatching { process.outputStream.close() }
            target.process = process
            target.outputThread = thread(name = "QuicOutput", isDaemon = true) { forward(target, process) }
            target.watchThread = thread(name = "QuicWatch", isDaemon = true) {
                try {
                    process.waitFor()
                } catch (_: InterruptedException) {
                }
                finish(target, notifyExit = true)
            }
            LogUtil.i(AppConfig.TAG, "QUIC: ${target.core.engine} client started on ${AppConfig.LOOPBACK}:${target.core.port}")
            if (!owns(target)) finish(target, notifyExit = false)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "QUIC: client start failed", e)
            target.rememberLine("start failed: ${e.message ?: e.javaClass.simpleName}")
            finish(target, notifyExit = true)
        }
    }

    internal fun processArguments(target: Session, configFile: File): List<String> =
        target.core.arguments(
            binary(target.context, target.core.engine).absolutePath,
            configFile.absolutePath,
            target.directory?.absolutePath.orEmpty(),
        )

    private fun sessionDirectory(target: Session): File {
        val directory = File(target.context.cacheDir, "quic/${target.id}")
        if (!directory.mkdirs() && !directory.isDirectory) error("Cannot create QUIC session directory")
        Os.chmod(directory.absolutePath, OsConstants.S_IRWXU)
        return directory
    }

    private fun forward(target: Session, process: Process) {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line -> relay(target, line) }
            }
        } catch (e: Exception) {
            if (owns(target)) LogUtil.w(AppConfig.TAG, "QUIC: output reader ended unexpectedly", e)
        }
    }

    internal fun relay(target: Session, line: String) {
        val text = target.core.redact(line).trim()
        if (text.isNotEmpty()) target.rememberLine(text)
        if (text.isEmpty()) return
        when {
            text.contains("ERROR", ignoreCase = true) || text.contains("FATAL", ignoreCase = true) ->
                LogUtil.e(AppConfig.TAG, "[quic] $text")
            text.contains("WARN", ignoreCase = true) -> LogUtil.w(AppConfig.TAG, "[quic] $text")
            else -> LogUtil.i(AppConfig.TAG, "[quic] $text")
        }
    }

    /** Waits for a real SOCKS5 no-auth greeting, not merely a running process or an open TCP port. */
    suspend fun awaitListening(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        while (session != null) {
            val current = session ?: return@withTimeoutOrNull false
            val process = current.process
            if (process != null && !isAlive(process)) return@withTimeoutOrNull false
            if (process != null && withContext(Dispatchers.IO) { answersSocks(current.core.port) }) {
                return@withTimeoutOrNull true
            }
            delay(READY_POLL_MS)
        }
        false
    } ?: false

    internal fun answersSocks(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(AppConfig.LOOPBACK, port), 500)
            socket.soTimeout = 1_000
            socket.getOutputStream().apply {
                write(byteArrayOf(0x05, 0x01, 0x00))
                flush()
            }
            val response = ByteArray(2)
            val read = socket.getInputStream().read(response)
            read == 2 && response.contentEquals(byteArrayOf(0x05, 0x00))
        }
    } catch (_: Exception) {
        false
    }

    private fun finish(target: Session, notifyExit: Boolean) {
        val owned = session === target
        val shouldNotify = notifyExit && owned && !target.stopRequested.get()
        if (owned) session = null
        if (!target.cleaned.compareAndSet(false, true)) {
            if (shouldNotify) target.onExit()
            return
        }
        if (shouldNotify || notifyExit) {
            val code = target.process?.let { runCatching { it.exitValue() }.getOrNull() }
            lastExit = buildString {
                append(target.core.engine.name.lowercase())
                if (code != null) append(" exit ").append(code)
                target.recentLines().takeLast(2).forEach { append(" — ").append(it) }
                // A failed protect drops the sidecar's socket into its own
                // VPN and the session dies without a word of its own; the
                // count belongs in the failure the user reads, not only in
                // a log line. (sing's protect_path client even accepts the
                // failure byte, so nothing downstream reports it.)
                target.protectServer?.let { bridge ->
                    if (bridge.failures.get() > 0) {
                        append(" — socket protection failed ")
                        append(bridge.failures.get())
                        append(" of ").append(bridge.requests.get())
                        append(" times (protect_requests=").append(bridge.requests.get())
                        append(" protect_failures=").append(bridge.failures.get()).append(')')
                    }
                }
            }.take(400)
        }
        var stopped = true
        try {
            stopped = target.process?.let(::endProcess) ?: true
        } catch (e: Exception) {
            stopped = false
            LogUtil.w(AppConfig.TAG, "QUIC: process cleanup failed", e)
        }
        target.protectServer?.close()
        target.naiveBridge?.close()
        if (stopped) {
            target.directory?.deleteRecursively()
        } else {
            LogUtil.e(AppConfig.TAG, "QUIC: child is still alive after bounded teardown")
        }
        if (shouldNotify) target.onExit()
    }

    private fun endProcess(process: Process): Boolean {
        process.destroy()
        if (awaitUntil(EXIT_WAIT_MS) { !isAlive(process) }) return true
        process.destroyForcibly()
        awaitUntil(EXIT_WAIT_MS) { !isAlive(process) }
        return !isAlive(process)
    }

    private fun isAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(EXIT_POLL_MS)
        }
        return condition()
    }

    /** Reaps only processes whose executable is one of this app's exact QUIC sidecar binaries. */
    internal fun matchesLiveProcess(context: Context, core: QuicCore): Boolean {
        val executable = binary(context, core.engine).absolutePath
        return File("/proc").listFiles().orEmpty().any { entry ->
            if (entry.name.toIntOrNull() == null) return@any false
            val command = runCatching { File(entry, "cmdline").readText().substringBefore('\u0000') }.getOrNull()
            if (command != executable) return@any false
            val environment = readProcWords(File(entry, "environ")).orEmpty()
            "$SESSION_ENV=1" in environment && "$IDENTITY_ENV=${core.identity}" in environment && answersSocks(core.port)
        }
    }

    private fun reapStale(context: Context) {
        val expected = QuicCore.Engine.entries.map { binary(context, it).absolutePath }.toSet()
        val stale = mutableListOf<Int>()
        File("/proc").listFiles()?.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            if (pid == android.os.Process.myPid()) return@forEach
            val command = runCatching {
                String(File(entry, "cmdline").readBytes(), Charsets.UTF_8).substringBefore('\u0000')
            }.getOrNull() ?: return@forEach
            // An exact own-binary path is ownership enough: a session child
            // carries SESSION_ENV, but a delay-test child does not, and its
            // orphan held the shared port just the same. A live owned
            // session is never reaped from under itself.
            val owned = session?.takeIf { !it.stopRequested.get() }
            if (command in expected && owned == null) stale += pid
        }
        if (stale.isEmpty()) return
        LogUtil.w(AppConfig.TAG, "QUIC: reaping ${stale.size} stale sidecar process(es) before start")
        stale.forEach { pid -> runCatching { android.os.Process.sendSignal(pid, OsConstants.SIGTERM) } }
        if (awaitUntil(EXIT_WAIT_MS) { stale.none { File("/proc/$it").exists() } }) return
        stale.filter { File("/proc/$it").exists() }.forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
        // SIGKILL is not instant either: the port is only free once the
        // process is gone, and the caller judges the port right after this.
        awaitUntil(EXIT_WAIT_MS) { stale.none { File("/proc/$it").exists() } }
    }

    private fun readProcWords(file: File): List<String>? = try {
        file.readBytes().toString(Charsets.UTF_8).split('\u0000').filter { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    internal class Session(
        val context: Context,
        val core: QuicCore,
        val onExit: () -> Unit,
        val id: String = UUID.randomUUID().toString(),
    ) {
        @Volatile var process: Process? = null
        @Volatile var protectServer: SidecarProtectServer? = null
        @Volatile var naiveBridge: NaiveTcpBridge? = null
        @Volatile var directory: File? = null
        @Volatile var outputThread: Thread? = null
        @Volatile var watchThread: Thread? = null
        val cleaned = AtomicBoolean(false)
        val stopRequested = AtomicBoolean(false)

        private val lines = ArrayDeque<String>()

        fun rememberLine(text: String) {
            synchronized(lines) {
                lines.addLast(text.take(200))
                while (lines.size > 8) lines.removeFirst()
            }
        }

        fun recentLines(): List<String> = synchronized(lines) { lines.toList() }
    }
}
