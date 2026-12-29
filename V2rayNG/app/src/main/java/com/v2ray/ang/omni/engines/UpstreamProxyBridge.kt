package com.v2ray.ang.omni.engines

import com.google.gson.Gson
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.Executors
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A loopback HTTP proxy that forwards through one TLS-wrapped upstream HTTP proxy
 * (the shape Opera's free proxies take).
 *
 * Omni's own HTTP profile speaks plain HTTP to its server, so it cannot talk to
 * those upstreams directly: the profile points at this bridge on loopback, and the
 * bridge does the TLS handshake and the Proxy-Authorization the upstream demands.
 * CONNECT and absolute-form requests are both carried; nothing is answered from
 * a cache or faked.
 */
class UpstreamProxyBridge(
    private val listenPort: Int,
    // The ranked failover list behind the single upstream. The bridge's
    // only mode today is Opera, whose ranked list is stored under that
    // name; a caller with another mode passes its own list provider. It
    // sits before upstreamProvider so the trailing lambda at call sites
    // still binds to upstreamProvider.
    private val upstreamListProvider: () -> List<Upstream> = {
        EngineBridgeConfig.loadList("opera")
    },
    private val upstreamProvider: () -> Upstream?,
) {

    /** The upstream refused our credentials (407) or rate-limited us (429). */
    class ProxyRefusedException(val status: Int, message: String) : IOException(message)

    data class Upstream(
        val host: String = "",
        val port: Int = 443,
        val username: String = "",
        val password: String = "",
        val sni: String = "",
        // The name the certificate must cover, kept apart from the wire
        // SNI: Opera's real sec-tunnel.com SNI is DPI-filtered on some
        // networks, so the wire may carry no SNI (or the IP) while the
        // certificate is still verified against the proxy hostname.
        // Blank (older saved upstreams) falls back to the SNI/host name.
        val certName: String = "",
        // The primary Opera form: no SNI on the wire at all (the
        // sec-tunnel.com name is DPI-filtered on some networks), while the
        // certificate is still verified against certName. Absent in older
        // saved upstreams, which deserializes as false.
        val noSni: Boolean = false,
    ) {
        val effectiveSni: String get() = if (noSni) "" else sni.ifBlank { host }
        val effectiveCertName: String
            get() = certName.ifBlank {
                // The raw saved SNI, not effectiveSni: a no-SNI copy of an
                // older upstream must not lose the name its certificate is
                // verified against.
                if (sni.any { it.isLetter() }) sni else host
            }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** host:port of the last upstream that carried a request; tried first. */
    @Volatile
    private var lastGoodKey: String? = null
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "omni-engine-bridge").apply { isDaemon = true }
    }

    val isRunning: Boolean get() = serverSocket?.isClosed == false

    fun start() {
        if (isRunning) return
        // The previous bridge instance may still be closing its listener
        // when a switch restarts this one on the same fixed port; a single
        // bind attempt died on that race and left the profile dialling a
        // dead port. Wait bounded for the port, then bind.
        val socket = ServerSocket()
        socket.reuseAddress = true
        val deadline = System.currentTimeMillis() + BIND_WAIT_MS
        while (true) {
            try {
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort))
                break
            } catch (error: java.net.BindException) {
                if (System.currentTimeMillis() >= deadline) throw error
                Thread.sleep(100L)
            }
        }
        serverSocket = socket
        workers.execute {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (error: IOException) {
                    break
                }
                workers.execute { handle(client) }
            }
        }
        LogUtil.i(TAG, "engine bridge listening on 127.0.0.1:$listenPort")
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                reply(output, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            val headers = ArrayList<String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                headers.add(line)
                if (headers.size > 128) {
                    reply(output, 431, "Request Header Fields Too Large")
                    return
                }
            }
            // The ranked list Opera proved at connect time, with the single
            // saved upstream as the fallback for older installs. Failover
            // walks this list: a dial failure or a 407 from one endpoint
            // moves to the next instead of killing the request, as long as
            // nothing has been sent to the client yet. Once bytes flow, the
            // request belongs to that upstream and is never replayed.
            val candidates = orderCandidates(
                (upstreamListProvider() + listOfNotNull(upstreamProvider()))
                    .filter { !it.host.isNullOrBlank() }
                    .distinctBy { "${it.host}:${it.port}" },
                lastGoodKey,
            )
            if (candidates.isEmpty()) {
                reply(output, 502, "No upstream proxy configured")
                return
            }
            var lastError: Exception? = null
            var refused407 = false
            var anySentToClient = false
            for (upstream in candidates) {
                var sentToClient = false
                try {
                    dialUpstream(upstream, DIAL_TIMEOUT_MS).use { remote ->
                        remote.soTimeout = TIMEOUT_MS
                        val remoteOut = remote.getOutputStream()
                        val remoteIn = BufferedInputStream(remote.getInputStream())
                        val authorization = if (upstream.username.isNotEmpty()) {
                            val basic = Base64.getEncoder().encodeToString(
                                "${upstream.username}:${upstream.password}".toByteArray(Charsets.UTF_8),
                            )
                            "Proxy-Authorization: Basic $basic\r\n"
                        } else {
                            ""
                        }
                        if (method == "CONNECT") {
                            remoteOut.write(
                                "CONNECT $target HTTP/1.1\r\nHost: $target\r\n$authorization\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            remoteOut.flush()
                            val statusLine = readLine(remoteIn) ?: throw IOException("upstream closed")
                            var line = readLine(remoteIn)
                            while (!line.isNullOrEmpty()) line = readLine(remoteIn)
                            val status = parseStatusLine(statusLine)
                            if (status == 407) {
                                // Credentials refused by this endpoint: the
                                // next ranked endpoint gets its turn.
                                throw ProxyRefusedException(407, "upstream refused credentials (407)")
                            }
                            if (status != 200) {
                                reply(output, 502, "Upstream refused CONNECT: $statusLine")
                                sentToClient = true
                                return
                            }
                            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            output.flush()
                            sentToClient = true
                            anySentToClient = true
                        } else {
                            val forwarded = StringBuilder()
                            forwarded.append(requestLine).append("\r\n")
                            for (header in headers) {
                                if (header.startsWith("Proxy-Authorization:", ignoreCase = true)) continue
                                if (header.startsWith("Proxy-Connection:", ignoreCase = true)) continue
                                forwarded.append(header).append("\r\n")
                            }
                            forwarded.append(authorization).append("\r\n")
                            remoteOut.write(forwarded.toString().toByteArray(Charsets.US_ASCII))
                            remoteOut.flush()
                            // From here the response may already be on its
                            // way to the client; no replay on another
                            // upstream. (A 407 to an absolute-form request
                            // therefore still reaches the client as-is.)
                            sentToClient = true
                            anySentToClient = true
                        }
                        lastGoodKey = "${upstream.host}:${upstream.port}"
                        relay(input, output, remoteIn, remoteOut)
                    }
                    return
                } catch (error: ProxyRefusedException) {
                    refused407 = true
                    lastError = error
                    LogUtil.w(TAG, "engine bridge upstream ${upstream.host} refused (407); failing over")
                } catch (error: Exception) {
                    lastError = error
                    LogUtil.w(
                        TAG,
                        "engine bridge upstream ${upstream.host} failed: ${error.javaClass.simpleName}" +
                            if (sentToClient) "" else "; failing over",
                    )
                    if (sentToClient) break
                }
            }
            LogUtil.w(TAG, "engine bridge request failed: ${lastError?.javaClass?.simpleName}")
            // Never write an error reply into a tunnel that already carried
            // bytes to the client.
            if (anySentToClient) return
            runCatching {
                reply(
                    output,
                    502,
                    if (refused407 && lastError is ProxyRefusedException) {
                        "Upstream refused credentials (407)"
                    } else {
                        "Upstream unreachable"
                    },
                )
            }
        }
    }

    private fun relay(clientIn: InputStream, clientOut: OutputStream, remoteIn: InputStream, remoteOut: OutputStream) {
        val up = workers.submit {
            runCatching { copy(clientIn, remoteOut) }
            runCatching { remoteOut.flush() }
        }
        runCatching { copy(remoteIn, clientOut) }
        runCatching { clientOut.flush() }
        up.cancel(true)
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun reply(output: OutputStream, code: Int, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        output.write(
            "HTTP/1.1 $code $text\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII),
        )
        output.write(body)
        output.flush()
    }

    companion object {
        private const val TAG = "OmniEngineBridge"
        private const val TIMEOUT_MS = 30_000
        private const val BIND_WAIT_MS = 3_000L

        /** One upstream dial (DNS race + TCP + TLS) never stalls longer. */
        private const val DIAL_TIMEOUT_MS = 10_000

        /** Reads one CRLF/LF-terminated line, bounded so a stranger cannot flood the bridge. */
        internal fun readLine(input: InputStream, limit: Int = 8192): String? {
            val bytes = ArrayList<Byte>(128)
            while (bytes.size < limit) {
                val next = input.read()
                if (next < 0) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.US_ASCII)
                if (next == '\n'.code) {
                    if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.removeAt(bytes.size - 1)
                    return String(bytes.toByteArray(), Charsets.US_ASCII)
                }
                bytes.add(next.toByte())
            }
            throw IOException("line too long")
        }

        private fun ArrayList<Byte>.toByteArray(): ByteArray = ByteArray(size) { this[it] }

        /** The numeric status of an HTTP status line, or 0 when it has none. */
        internal fun parseStatusLine(statusLine: String): Int =
            statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0

        /**
         * [candidates] in failover order: the last upstream that carried a
         * request first, the rest in their ranked order.
         */
        internal fun orderCandidates(
            candidates: List<Upstream>,
            lastGoodKey: String?,
        ): List<Upstream> {
            if (lastGoodKey == null) return candidates
            val good = candidates.firstOrNull { "${it.host}:${it.port}" == lastGoodKey }
                ?: return candidates
            return listOf(good) + candidates.filter { it !== good }
        }

        /**
         * Dials [upstream] and wraps the connection in TLS with the upstream's SNI,
         * verifying the certificate against that name. The hostname resolves
         * through the racing DoH resolver and every address it returns is
         * tried inside one [timeoutMs] budget; soTimeout is set before the
         * handshake so a silent peer can never hang it. Shared with the live
         * proxy checks so a server is tested the same way it will be used.
         */
        fun dialUpstream(upstream: Upstream, timeoutMs: Int = 8_000): SSLSocket {
            val deadline = System.currentTimeMillis() + timeoutMs
            val addresses = try {
                DohDns.lookup(upstream.host)
            } catch (error: Exception) {
                throw EngineNet.staged("DNS", error)
            }
            if (addresses.isEmpty()) {
                throw EngineNet.StageException("DNS", "no address for ${upstream.host}")
            }
            var lastError: Exception? = null
            for (address in addresses) {
                val remaining = (deadline - System.currentTimeMillis()).toInt()
                if (remaining <= 0) break
                try {
                    return dialAddress(upstream, address, remaining)
                } catch (error: Exception) {
                    lastError = error
                }
            }
            throw EngineNet.staged("TCP/TLS", lastError ?: IOException("no address answered"))
        }

        private fun dialAddress(upstream: Upstream, address: InetAddress, timeoutMs: Int): SSLSocket {
            val plain = Socket()
            try {
                plain.soTimeout = timeoutMs
                plain.connect(InetSocketAddress(address, upstream.port), timeoutMs)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val sni = upstream.effectiveSni
                val certName = upstream.effectiveCertName
                // The peer host handed to createSocket is the certificate
                // name endpoint identification checks; the wire SNI below
                // is a separate choice and may be absent (IP form) without
                // weakening that check.
                val tls = factory.createSocket(plain, certName, upstream.port, true) as SSLSocket
                // Before the handshake, not after: a peer that accepts TCP and
                // then says nothing must die inside the budget, not hang.
                tls.soTimeout = timeoutMs
                val parameters = tls.sslParameters
                parameters.serverNames =
                    if (sni.any { it.isLetter() }) listOf(SNIHostName(sni)) else emptyList()
                if (certName.any { it.isLetter() }) {
                    parameters.endpointIdentificationAlgorithm = "HTTPS"
                }
                tls.sslParameters = parameters
                tls.startHandshake()
                return tls
            } catch (error: Exception) {
                runCatching { plain.close() }
                throw error
            }
        }

        /**
         * Proves an upstream really carries traffic: a CONNECT through it,
         * then a generate-204 request inside that tunnel. The plain-HTTP
         * cp.cloudflare.com:80 form goes first (the reference clients'
         * order; it needs no inner TLS handshake and answers 204), and the
         * TLS www.gstatic.com form is the fallback for proxies that only
         * carry CONNECT to 443. A 407/429 refusal is final for this
         * upstream and is reported at once, not masked by the fallback.
         * Returns the HTTP status of the generate-204 answer.
         */
        fun probeUpstream(upstream: Upstream, timeoutMs: Int = 7_000): Int {
            try {
                return probeVia(upstream, "cp.cloudflare.com", 80, useTls = false, timeoutMs)
            } catch (error: ProxyRefusedException) {
                throw error
            } catch (error: Exception) {
                LogUtil.w(
                    TAG,
                    "opera probe via cp.cloudflare.com failed for ${upstream.host}: " +
                        error.javaClass.simpleName,
                )
            }
            return probeVia(upstream, "www.gstatic.com", 443, useTls = true, timeoutMs)
        }

        private fun probeVia(
            upstream: Upstream,
            targetHost: String,
            targetPort: Int,
            useTls: Boolean,
            timeoutMs: Int,
        ): Int {
            dialUpstream(upstream, timeoutMs).use { socket ->
                socket.soTimeout = timeoutMs
                val out = socket.getOutputStream()
                val input = BufferedInputStream(socket.getInputStream())
                val authorization = if (upstream.username.isNotEmpty()) {
                    val basic = Base64.getEncoder().encodeToString(
                        "${upstream.username}:${upstream.password}".toByteArray(Charsets.UTF_8),
                    )
                    "Proxy-Authorization: Basic $basic\r\n"
                } else {
                    ""
                }
                out.write(
                    ("CONNECT $targetHost:$targetPort HTTP/1.1\r\n" +
                        "Host: $targetHost:$targetPort\r\n$authorization\r\n")
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                val statusLine = readLine(input) ?: throw IOException("upstream closed")
                var line = readLine(input)
                while (!line.isNullOrEmpty()) line = readLine(input)
                val status = parseStatusLine(statusLine)
                if (status != 200) {
                    if (status == 407 || status == 429) {
                        throw ProxyRefusedException(
                            status,
                            "proxy credentials refused or rate-limited (HTTP $status)",
                        )
                    }
                    throw EngineNet.StageException("CONNECT", "refused: $statusLine")
                }
                val innerOut: OutputStream
                val innerIn: InputStream
                if (useTls) {
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val inner = factory.createSocket(socket, targetHost, targetPort, false) as SSLSocket
                    val parameters = inner.sslParameters
                    parameters.serverNames = listOf(SNIHostName(targetHost))
                    parameters.endpointIdentificationAlgorithm = "HTTPS"
                    inner.sslParameters = parameters
                    inner.soTimeout = timeoutMs
                    inner.startHandshake()
                    innerOut = inner.getOutputStream()
                    innerIn = BufferedInputStream(inner.getInputStream())
                } else {
                    innerOut = out
                    innerIn = input
                }
                innerOut.write(
                    "GET /generate_204 HTTP/1.1\r\nHost: $targetHost\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                innerOut.flush()
                val responseLine = readLine(innerIn)
                    ?: throw IOException("no answer through upstream")
                return parseStatusLine(responseLine).takeIf { it > 0 }
                    ?: throw IOException("bad answer through upstream: $responseLine")
            }
        }
    }
}

/** Where each engine's chosen upstream is kept, so the bridge service can restart alone. */
object EngineBridgeConfig {
    private val gson = Gson()

    fun save(engine: String, upstream: UpstreamProxyBridge.Upstream) {
        MmkvManager.encodeSettings("omni_bridge_$engine", gson.toJson(upstream))
    }

    fun load(engine: String): UpstreamProxyBridge.Upstream? {
        val text = MmkvManager.decodeSettingsString("omni_bridge_$engine").orEmpty()
        if (text.isBlank()) return null
        return runCatching { gson.fromJson(text, UpstreamProxyBridge.Upstream::class.java) }.getOrNull()
    }

    /**
     * The ranked upstream list behind the single saved upstream: proven
     * endpoints fastest first, the rest behind them, so the bridge can fail
     * over without a fresh discover. The head is also saved as the single
     * upstream older readers expect.
     */
    fun saveList(engine: String, upstreams: List<UpstreamProxyBridge.Upstream>) {
        MmkvManager.encodeSettings("omni_bridge_${engine}_list", gson.toJson(upstreams))
        upstreams.firstOrNull()?.let { save(engine, it) }
    }

    fun loadList(engine: String): List<UpstreamProxyBridge.Upstream> {
        val text = MmkvManager.decodeSettingsString("omni_bridge_${engine}_list").orEmpty()
        if (text.isBlank()) return emptyList()
        return parseUpstreamList(text)
    }

    /** Drops the saved upstream and its ranked list (stale credentials). */
    fun clear(engine: String) {
        MmkvManager.encodeSettings("omni_bridge_$engine", "")
        MmkvManager.encodeSettings("omni_bridge_${engine}_list", "")
    }

    internal fun parseUpstreamList(text: String): List<UpstreamProxyBridge.Upstream> {
        val type = object : com.google.gson.reflect.TypeToken<List<UpstreamProxyBridge.Upstream>>() {}.type
        val parsed = runCatching {
            gson.fromJson<List<UpstreamProxyBridge.Upstream>>(text, type)
        }.getOrNull().orEmpty()
        return parsed.filter { !it.host.isNullOrBlank() }
    }
}
