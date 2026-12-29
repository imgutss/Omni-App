package com.v2ray.ang.omni.engines

import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Automatic Tor bridges for the Tor the Aether core already runs.
 *
 * The core fetches its own bridges (moat settings/builtin, onionoo relays)
 * when a profile says bridges=auto. This engine is the app-side complement:
 * it asks more public sources, live-tests what comes back from this network,
 * keeps the reachable ones, and writes them into Tor profiles as their own
 * bridge lines (bridges=own), so a network that blocks the core's fetch
 * endpoints still has a way in. Sources, all public and read-only:
 *
 * - Tor Project moat circumvention API (settings for this country, builtin);
 * - scriptzteam/Tor-Bridges-Collector-v2 tested lists (obfs4, webtunnel);
 * - center2055/OnionHop-Bridges-Collector tested lists (obfs4, webtunnel,
 *   snowflake).
 *
 * Nothing is invented: a line only reaches a profile after a source handed
 * it out and, for obfs4/webtunnel, after it answered from this network.
 * Snowflake/meek lines carry placeholder addresses and reach Tor through a
 * broker/front, so only the front's reachability can be probed; those lines
 * are kept unproven rather than called healthy, and the final proof is
 * always real Tor traffic, never this probe.
 *
 * This is the original 1.0.4 shape, restored as ordered: fetch every source
 * first, then live-test the shuffled candidates. The 1.0.5/1.0.6 speed work
 * (streaming pipeline, early stop, short probe budgets, stale cache) is
 * gone on purpose; do not re-add it without a fresh order.
 */
object TorBridgesEngine {

    const val GROUP_NAME = "Tor bridges"

    private const val PREF_LINES = "omni_tor_bridge_lines"
    private const val PREF_AT = "omni_tor_bridge_at"
    private const val PREF_MANUAL = "omni_tor_bridge_manual"

    /** Transports lyrebird beside the core speaks and this engine handles. */
    val transports = listOf("obfs4", "webtunnel", "snowflake", "meek_lite")

    private const val TEST_CAP_PER_TRANSPORT = 80
    private const val KEEP_PER_TRANSPORT = 8
    private const val KEEP_FRONTED = 2
    private const val PROBE_PARALLEL = 32
    private const val PROBE_TIMEOUT_MS = 6_000

    /** One bridge line, read the way torrc writes it. */
    data class Bridge(
        val line: String,
        val transport: String,
        val host: String?,
        val port: Int?,
        val urlHost: String?,
        val front: String?,
    )

    /** What one source answered: lines taken, or the honest error. */
    data class SourceResult(val name: String, val lines: Int, val error: String?)

    data class FetchReport(val candidates: List<Bridge>, val sources: List<SourceResult>)

    enum class ProbeKind { TCP_OPEN, TLS_OK, FRONT_TLS_OK, UNREACHABLE }

    data class Tested(
        val bridge: Bridge,
        val kind: ProbeKind,
        val latencyMs: Long?,
        val error: String?,
    ) {
        val reachable: Boolean get() = kind != ProbeKind.UNREACHABLE
    }

    data class ApplyReport(val appliedTo: List<String>, val skipped: List<String>)

    // ------------------------------------------------------------------ parse

    /**
     * Reads one bridge line, or null when it is not a usable line of a
     * transport we handle: obfs4 needs its cert, webtunnel and snowflake
     * need their https url, every line needs an address token.
     */
    fun parseLine(raw: String): Bridge? {
        val line = raw.trim().removePrefix("Bridge ").removePrefix("bridge ").trim()
        if (line.isEmpty() || line.startsWith("#")) return null
        val words = line.split(Regex("\\s+"))
        val transport = words.firstOrNull()?.lowercase(Locale.ROOT) ?: return null
        if (transport !in transports) return null
        val address = words.getOrNull(1) ?: return null
        val (host, port) = splitAddress(address) ?: return null
        val args = words.drop(2)
            .mapNotNull { word ->
                val at = word.indexOf('=')
                if (at <= 0) null else word.substring(0, at).lowercase(Locale.ROOT) to word.substring(at + 1)
            }
            .toMap()
        when (transport) {
            "obfs4" -> if (args["cert"].isNullOrBlank()) return null
            "webtunnel", "snowflake" -> if (args["url"]?.startsWith("https://") != true) return null
        }
        val urlHost = args["url"]?.let { runCatching { URI(it).host }.getOrNull() }
        if ((transport == "webtunnel" || transport == "snowflake") && urlHost.isNullOrBlank()) return null
        val front = args["fronts"]?.split(',')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: args["front"]?.trim()?.takeIf { it.isNotEmpty() }
        return Bridge(line = line, transport = transport, host = host, port = port, urlHost = urlHost, front = front)
    }

    /** The usable bridge lines in [text], one per line, duplicates dropped. */
    fun parseLines(text: String): List<Bridge> =
        text.lines().mapNotNull(::parseLine).distinctBy { it.line }

    /** Bridge lines out of a moat circumvention/settings reply. */
    fun parseMoatSettings(json: String): List<Bridge> = runCatching {
        val root = JsonParser.parseString(json).asJsonObject
        root.getAsJsonArray("settings")?.flatMap { setting ->
            setting.asJsonObject.getAsJsonObject("bridges")
                ?.getAsJsonArray("bridge_strings")
                ?.mapNotNull { parseLine(it.asString) }
                .orEmpty()
        }.orEmpty()
    }.getOrDefault(emptyList()).distinctBy { it.line }

    /** Bridge lines out of a moat circumvention/builtin reply (transport to lines). */
    fun parseMoatBuiltin(json: String): List<Bridge> = runCatching {
        val root = JsonParser.parseString(json).asJsonObject
        root.entrySet().flatMap { (_, value) ->
            if (value.isJsonArray) {
                value.asJsonArray.mapNotNull { element ->
                    element.takeIf { it.isJsonPrimitive }?.let { parseLine(it.asString) }
                }
            } else {
                emptyList()
            }
        }
    }.getOrDefault(emptyList()).distinctBy { it.line }

    private fun splitAddress(address: String): Pair<String, Int>? {
        val host: String
        val portText: String
        if (address.startsWith("[")) {
            val close = address.indexOf(']')
            if (close < 0 || address.getOrNull(close + 1) != ':') return null
            host = address.substring(1, close)
            portText = address.substring(close + 2)
        } else {
            val at = address.lastIndexOf(':')
            if (at <= 0) return null
            host = address.substring(0, at)
            portText = address.substring(at + 1)
        }
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (host.isBlank()) return null
        return host to port
    }

    // ------------------------------------------------------------------ fetch

    private data class Source(
        val name: String,
        val fetch: suspend (OkHttpClient) -> List<Bridge>,
    )

    private fun sources(): List<Source> = listOf(
        Source("Tor Project moat (settings)") { client ->
            val country = detectCountry(client)
            val body = country?.let { "{\"country\":\"$it\"}" } ?: "{}"
            val request = Request.Builder()
                .url("https://bridges.torproject.org/moat/circumvention/settings")
                .header("Content-Type", "application/vnd.api+json")
                .header("Accept", "application/vnd.api+json")
                .post(body.toRequestBody("application/vnd.api+json".toMediaType()))
                .build()
            parseMoatSettings(getText(client, request))
        },
        Source("Tor Project moat (builtin)") { client ->
            val request = Request.Builder()
                .url("https://bridges.torproject.org/moat/circumvention/builtin")
                .header("Accept", "application/vnd.api+json")
                .get()
                .build()
            parseMoatBuiltin(getText(client, request))
        },
        Source("scriptzteam collector (obfs4)") { client ->
            parseLines(getText(client, get("https://raw.githubusercontent.com/scriptzteam/Tor-Bridges-Collector-v2/refs/heads/main/bridges/obfs4_tested.txt")))
        },
        Source("scriptzteam collector (webtunnel)") { client ->
            parseLines(getText(client, get("https://raw.githubusercontent.com/scriptzteam/Tor-Bridges-Collector-v2/refs/heads/main/bridges/webtunnel_tested.txt")))
        },
        Source("OnionHop collector (obfs4)") { client ->
            parseLines(getText(client, get("https://raw.githubusercontent.com/center2055/OnionHop-Bridges-Collector/main/bridge/obfs4_tested.txt")))
        },
        Source("OnionHop collector (webtunnel)") { client ->
            parseLines(getText(client, get("https://raw.githubusercontent.com/center2055/OnionHop-Bridges-Collector/main/bridge/webtunnel_tested.txt")))
        },
        Source("OnionHop collector (snowflake)") { client ->
            parseLines(getText(client, get("https://raw.githubusercontent.com/center2055/OnionHop-Bridges-Collector/main/bridge/snowflake_tested.txt")))
        },
    )

    private fun get(url: String): Request = Request.Builder().url(url).get().build()

    private fun getText(client: OkHttpClient, request: Request): String =
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body?.string() ?: throw IOException("empty answer")
        }

    /** The country this network looks like, for moat settings; null when unknown. */
    private fun detectCountry(client: OkHttpClient): String? = runCatching {
        getText(client, get("https://www.cloudflare.com/cdn-cgi/trace"))
            .lines()
            .firstNotNullOfOrNull { line ->
                if (!line.startsWith("loc=")) {
                    null
                } else {
                    line.removePrefix("loc=").trim().lowercase(Locale.ROOT)
                        .takeIf { it.length == 2 && it.all(Char::isLetter) }
                }
            }
    }.getOrNull()

    /**
     * Asks every source at once and waits for all of them: each source is
     * named with its line count or its honest error, and the candidates are
     * every line handed out, duplicates dropped.
     */
    suspend fun fetchAll(): FetchReport = coroutineScope {
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(DohDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
        val answers = sources().map { source ->
            async(Dispatchers.IO) {
                try {
                    val bridges = source.fetch(client)
                    bridges to SourceResult(source.name, bridges.size, null)
                } catch (error: Exception) {
                    emptyList<Bridge>() to SourceResult(
                        source.name,
                        0,
                        error.message ?: error.javaClass.simpleName,
                    )
                }
            }
        }.awaitAll()
        FetchReport(
            candidates = answers.flatMap { it.first }.distinctBy { it.line },
            sources = answers.map { it.second },
        )
    }

    // ------------------------------------------------------------------- test

    /**
     * Live-tests [candidates] from this network: per transport a shuffled
     * cap of [TEST_CAP_PER_TRANSPORT], [PROBE_PARALLEL] probes at a time,
     * every queued bridge tested, [onProgress] reporting done of total.
     */
    suspend fun testAll(
        candidates: List<Bridge>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<Tested> = coroutineScope {
        val queue = transports.flatMap { transport ->
            candidates.filter { it.transport == transport }
                .shuffled()
                .take(TEST_CAP_PER_TRANSPORT)
        }
        val done = AtomicInteger(0)
        val semaphore = Semaphore(PROBE_PARALLEL)
        queue.map { bridge ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val tested = probe(bridge)
                    onProgress(done.incrementAndGet(), queue.size)
                    tested
                }
            }
        }.awaitAll()
    }

    /**
     * Live-tests one bridge from this network: a TCP connect for obfs4, a
     * full TLS handshake to the bridge's own url host for webtunnel, and a
     * TLS handshake to the front for snowflake/meek (their bridge address is
     * a placeholder; the front is all that can be probed).
     */
    private fun probe(bridge: Bridge): Tested {
        val started = System.currentTimeMillis()
        return try {
            val kind = when (bridge.transport) {
                "obfs4" -> {
                    val host = bridge.host ?: throw IOException("no address")
                    val port = bridge.port ?: throw IOException("no port")
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS)
                    }
                    ProbeKind.TCP_OPEN
                }
                "webtunnel" -> {
                    tlsHandshake(bridge.urlHost ?: throw IOException("no url host"))
                    ProbeKind.TLS_OK
                }
                else -> {
                    tlsHandshake(bridge.front ?: bridge.urlHost ?: throw IOException("no front"))
                    ProbeKind.FRONT_TLS_OK
                }
            }
            Tested(bridge, kind, System.currentTimeMillis() - started, null)
        } catch (error: Exception) {
            Tested(bridge, ProbeKind.UNREACHABLE, null, error.javaClass.simpleName)
        }
    }

    /**
     * A real TLS handshake to [host]:443: name resolved through DoH, SNI and
     * hostname checked, the socket timeout set before the handshake so it
     * cannot hang past [PROBE_TIMEOUT_MS].
     */
    private fun tlsHandshake(host: String) {
        val address = DohDns.lookup(host).firstOrNull()
            ?: throw IOException("no address for $host")
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        (factory.createSocket() as SSLSocket).use { socket ->
            socket.connect(InetSocketAddress(address, 443), PROBE_TIMEOUT_MS)
            socket.soTimeout = PROBE_TIMEOUT_MS
            socket.sslParameters = socket.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            socket.startHandshake()
        }
    }

    /**
     * The lines worth keeping from [tested]: reachable obfs4/webtunnel by
     * latency, then fronted transports (snowflake/meek) whose front answered
     * first and unproven ones after, since a silent front probe does not
     * prove Snowflake dead. Order is the order the core is handed them.
     */
    fun pickLines(tested: List<Tested>): List<String> {
        val lines = ArrayList<String>()
        for (transport in listOf("obfs4", "webtunnel")) {
            tested.filter { it.bridge.transport == transport && it.reachable }
                .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
                .take(KEEP_PER_TRANSPORT)
                .forEach { lines.add(it.bridge.line) }
        }
        for (transport in listOf("snowflake", "meek_lite")) {
            tested.filter { it.bridge.transport == transport }
                .sortedWith(compareBy({ !it.reachable }, { it.latencyMs ?: Long.MAX_VALUE }))
                .take(KEEP_FRONTED)
                .forEach { lines.add(it.bridge.line) }
        }
        return lines.distinct()
    }

    // ------------------------------------------------------------------ store

    /** Keeps [lines] as the last tested set, with when they were tested. */
    fun saveLines(lines: List<String>) {
        MmkvManager.encodeSettings(PREF_LINES, lines.joinToString("\n"))
        MmkvManager.encodeSettings(PREF_AT, System.currentTimeMillis())
    }

    fun storedLines(): List<String> =
        MmkvManager.decodeSettingsString(PREF_LINES).orEmpty()
            .lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun storedAt(): Long = MmkvManager.decodeSettingsLong(PREF_AT, 0L)

    /** Lines the person pasted by hand, kept apart from the fetched set. */
    fun saveManual(text: String): List<Bridge> {
        val bridges = parseLines(text)
        MmkvManager.encodeSettings(PREF_MANUAL, bridges.joinToString("\n") { it.line })
        return bridges
    }

    fun manualLines(): List<String> =
        MmkvManager.decodeSettingsString(PREF_MANUAL).orEmpty()
            .lines().map { it.trim() }.filter { it.isNotEmpty() }

    // ------------------------------------------------------------------ apply

    /** Existing profiles that run Tor, as guid to remarks, for the apply button's honest label. */
    fun torProfiles(): List<Pair<String, String>> =
        MmkvManager.decodeAllServerList().distinct().mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            if (profile.configType == EConfigType.AETHER &&
                profile.aetherTor in listOf("only", "reverse", "chain")
            ) {
                guid to profile.remarks
            } else {
                null
            }
        }

    /**
     * Writes [lines] into every existing Tor profile as its own bridges.
     * Profiles built from a hand-written core command are skipped and named,
     * because their bridge fields would be ignored; so is any profile the
     * normalizer refuses.
     */
    fun applyToTorProfiles(lines: List<String>): ApplyReport {
        require(lines.isNotEmpty()) { "no bridge lines to apply" }
        val applied = ArrayList<String>()
        val skipped = ArrayList<String>()
        for ((guid, remarks) in torProfiles()) {
            val profile = MmkvManager.decodeServerConfig(guid)
            if (profile == null) {
                skipped.add(remarks)
                continue
            }
            if (!profile.aetherCommand.isNullOrBlank()) {
                skipped.add(remarks)
                continue
            }
            profile.aetherTorBridges = "own"
            profile.aetherTorBridgeLines = lines.joinToString("\n")
            if (AetherFmt.normalize(profile) != null) {
                skipped.add(remarks)
                continue
            }
            MmkvManager.encodeServerConfig(guid, profile)
            applied.add(remarks)
        }
        return ApplyReport(applied, skipped)
    }

    /**
     * A Tor-only profile carrying [lines] as its own bridges, saved in this
     * engine's group; returns its guid, empty when storage failed.
     */
    fun saveTorProfile(lines: List<String>): String {
        require(lines.isNotEmpty()) { "no bridge lines to apply" }
        val profile = ProfileItem(
            configType = EConfigType.AETHER,
            remarks = "Tor (bridges)",
            description = "Tor alone through tested bridges",
            aetherProtocol = "masque",
            aetherTransport = "h2",
            aetherTor = "only",
            aetherTorBridges = "own",
            aetherTorBridgeLines = lines.joinToString("\n"),
            aetherTorRelays = "auto",
        )
        val problem = AetherFmt.normalize(profile)
        check(problem == null) { "Tor bridge profile refused: $problem" }
        return EngineProfiles.saveProfile(GROUP_NAME, profile)
    }
}
