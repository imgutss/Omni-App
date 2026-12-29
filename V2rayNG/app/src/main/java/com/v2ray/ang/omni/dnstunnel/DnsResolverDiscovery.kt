package com.v2ray.ang.omni.dnstunnel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.SSLSocketFactory

/** How a resolver was reached during discovery. */
enum class ResolverTransport { UDP, DOT, DOH }

/**
 * One measured resolver. Every field is observed on the wire; a resolver
 * that never answered simply has [answered] = false and no invented numbers.
 */
data class DiscoveredResolver(
    val endpoint: String,
    val transport: ResolverTransport,
    val answered: Boolean,
    val medianRttMs: Long? = null,
    val successRate: Double = 0.0,
    /** The reply carried an EDNS OPT record (large answers are possible). */
    val edns: Boolean = false,
    /** Largest answer size seen, bytes. */
    val maxAnswerBytes: Int = 0,
    /** A name that cannot exist came back as NOERROR with an answer. */
    val nxdomainHijack: Boolean = false,
    val systemDns: Boolean = false,
) {
    /** Usable for a tunnel: answers, and does not forge NXDOMAIN replies. */
    val healthy: Boolean get() = answered && !nxdomainHijack && successRate >= 0.5
}

/** Pure DNS wire helpers, unit-tested without a network. */
internal object DnsWire {
    fun buildQuery(domain: String, id: Int, type: Int = 1, ednsBufferSize: Int = 1232): ByteArray {
        val labels = domain.trim().trimEnd('.').split('.')
        require(labels.isNotEmpty() && labels.all { it.isNotEmpty() && it.length <= 63 })
        val out = ByteArrayOutputStream()
        out.write((id ushr 8) and 255); out.write(id and 255)
        out.write(byteArrayOf(1, 0, 0, 1, 0, 0, 0, 0, 0, if (ednsBufferSize > 0) 1 else 0))
        labels.forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size); out.write(bytes)
        }
        out.write(0)
        out.write(byteArrayOf(0, type.toByte(), 0, 1))
        if (ednsBufferSize > 0) {
            // OPT: root name, type 41, class = UDP payload size, TTL 0, no options.
            out.write(0)
            out.write(byteArrayOf(0, 41, (ednsBufferSize ushr 8).toByte(), ednsBufferSize.toByte(), 0, 0, 0, 0, 0, 0))
        }
        return out.toByteArray()
    }

    data class Reply(
        val rcode: Int,
        val truncated: Boolean,
        val answerCount: Int,
        val additionalCount: Int,
        val sizeBytes: Int,
        val hasOpt: Boolean,
    )

    /** Parses header counts and walks sections far enough to find an OPT. */
    fun parseReply(queryId: Int, response: ByteArray): Reply? {
        if (response.size < 12) return null
        val id = ((response[0].toInt() and 255) shl 8) or (response[1].toInt() and 255)
        if (id != queryId) return null
        if (response[2].toInt() and 0x80 == 0) return null // not a response
        fun count(offset: Int) = ((response[offset].toInt() and 255) shl 8) or (response[offset + 1].toInt() and 255)
        val questions = count(4)
        val answers = count(6)
        val authorities = count(8)
        val additionals = count(10)
        var pos = 12
        repeat(questions) {
            pos = skipName(response, pos) ?: return null
            pos += 4
            if (pos > response.size) return null
        }
        var hasOpt = false
        repeat(answers + authorities + additionals) { index ->
            pos = skipName(response, pos) ?: return null
            if (pos + 10 > response.size) return null
            val type = ((response[pos].toInt() and 255) shl 8) or (response[pos + 1].toInt() and 255)
            if (index >= answers + authorities && type == 41) hasOpt = true
            val rdLength = ((response[pos + 8].toInt() and 255) shl 8) or (response[pos + 9].toInt() and 255)
            pos += 10 + rdLength
            if (pos > response.size) return null
        }
        return Reply(
            rcode = response[3].toInt() and 0x0f,
            truncated = response[2].toInt() and 0x02 != 0,
            answerCount = answers,
            additionalCount = additionals,
            sizeBytes = response.size,
            hasOpt = hasOpt,
        )
    }

    private fun skipName(message: ByteArray, start: Int): Int? {
        var pos = start
        while (true) {
            if (pos >= message.size) return null
            val length = message[pos].toInt() and 255
            when {
                length == 0 -> return pos + 1
                length and 0xc0 == 0xc0 -> return if (pos + 2 <= message.size) pos + 2 else null
                length and 0xc0 != 0 -> return null
                else -> pos += 1 + length
            }
        }
    }
}

/**
 * Layer 1: find resolvers that really work on this network — EDNS and
 * answer-size probe, NXDOMAIN-hijack detection, DoH/DoT scan — ranked and
 * remembered per network so the next connect starts from evidence.
 */
object DnsResolverDiscovery {
    private val random = SecureRandom()

    /** Well-known public resolvers probed alongside the network's own DNS. */
    val PUBLIC_UDP = listOf(
        "8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1", "9.9.9.9", "149.112.112.112",
        "208.67.222.222", "208.67.220.220", "94.140.14.14", "94.140.15.15",
        "185.228.168.9", "76.76.2.2", "8.26.56.26", "45.90.28.0",
    )
    val PUBLIC_DOH = listOf(
        "https://dns.google/dns-query",
        "https://cloudflare-dns.com/dns-query",
        "https://dns.quad9.net/dns-query",
    )
    val PUBLIC_DOT = listOf("dns.google", "one.one.one.one", "dns.quad9.net")

    private const val CONTROL_DOMAIN = "example.com"
    private const val STORE_PREFIX = "omni_dns_tunnel_resolvers_"
    private const val STORE_MAX_AGE_MS = 7L * 24 * 3600 * 1000

    /** The network's own DNS servers, as the system reports them. */
    fun systemDnsServers(context: Context): List<String> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = manager.activeNetwork ?: return emptyList()
        val properties = manager.getLinkProperties(network) ?: return emptyList()
        return properties.dnsServers.mapNotNull { it.hostAddress }.distinct()
    }

    /**
     * Stable-enough identity of the current network for per-network memory:
     * transport + system DNS + search domains. No SSID (needs location
     * permission) and no identifiers leave the device; only a hash is kept.
     */
    fun networkFingerprint(context: Context): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager?.activeNetwork
        val capabilities = network?.let { manager.getNetworkCapabilities(it) }
        val properties = network?.let { manager.getLinkProperties(it) }
        val transport = when {
            capabilities == null -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val material = buildString {
            append(transport)
            append('|').append(properties?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }.orEmpty())
            append('|').append(properties?.domains.orEmpty())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Probes [custom] plus system and public resolvers. [onProgress] fires
     * as each resolver finishes so the page fills in live.
     */
    suspend fun discover(
        context: Context,
        custom: List<String> = emptyList(),
        includeEncrypted: Boolean = true,
        timeoutMs: Int = 2_500,
        onProgress: (DiscoveredResolver) -> Unit = {},
    ): List<DiscoveredResolver> = coroutineScope {
        val system = systemDnsServers(context)
        val udpTargets = (custom + system + PUBLIC_UDP)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val gate = Semaphore(12)
        val jobs = udpTargets.map { endpoint ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    probeUdp(endpoint, endpoint in system, timeoutMs).also(onProgress)
                }
            }
        } + if (includeEncrypted) {
            PUBLIC_DOH.map { endpoint ->
                async(Dispatchers.IO) { gate.withPermit { probeDoh(endpoint, timeoutMs).also(onProgress) } }
            } + PUBLIC_DOT.map { endpoint ->
                async(Dispatchers.IO) { gate.withPermit { probeDot(endpoint, timeoutMs).also(onProgress) } }
            }
        } else {
            emptyList()
        }
        rank(jobs.awaitAll())
    }

    /** Healthy first, then success rate, EDNS, answer size, latency. */
    fun rank(results: List<DiscoveredResolver>): List<DiscoveredResolver> = results.sortedWith(
        compareByDescending<DiscoveredResolver> { it.healthy }
            .thenByDescending { it.answered }
            .thenByDescending { it.successRate }
            .thenByDescending { it.edns }
            .thenByDescending { it.maxAnswerBytes }
            .thenBy { it.medianRttMs ?: Long.MAX_VALUE }
            .thenBy { it.endpoint },
    )

    private fun probeUdp(endpoint: String, systemDns: Boolean, timeoutMs: Int): DiscoveredResolver {
        val host = endpoint.substringBeforeLast(':').trim('[', ']')
        val port = endpoint.substringAfterLast(':', "53").toIntOrNull()?.takeIf { it in 1..65535 } ?: 53
        val rtts = mutableListOf<Long>()
        var edns = false
        var maxSize = 0
        var hijack = false
        repeat(3) {
            val reply = udpQuery(host, port, CONTROL_DOMAIN, timeoutMs)
            if (reply != null && reply.second.rcode == 0) {
                rtts += reply.first
                edns = edns || reply.second.hasOpt
                maxSize = maxOf(maxSize, reply.second.sizeBytes)
            }
        }
        if (rtts.isNotEmpty()) {
            // A random label under a real zone cannot exist; NOERROR with an
            // answer means something on the path forges replies.
            val label = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }
            val probe = udpQuery(host, port, "$label.$CONTROL_DOMAIN", timeoutMs)
            if (probe != null && probe.second.rcode == 0 && probe.second.answerCount > 0) {
                hijack = true
            }
        }
        return DiscoveredResolver(
            endpoint = if (port == 53) host else "$host:$port",
            transport = ResolverTransport.UDP,
            answered = rtts.isNotEmpty(),
            medianRttMs = rtts.sorted().getOrNull(rtts.size / 2),
            successRate = rtts.size / 3.0,
            edns = edns,
            maxAnswerBytes = maxSize,
            nxdomainHijack = hijack,
            systemDns = systemDns,
        )
    }

    private fun udpQuery(host: String, port: Int, domain: String, timeoutMs: Int): Pair<Long, DnsWire.Reply>? =
        runCatching {
            val id = random.nextInt(65536)
            val query = DnsWire.buildQuery(domain, id)
            val address = InetAddress.getByName(host)
            DatagramSocket().use { socket ->
                socket.connect(address, port)
                socket.soTimeout = timeoutMs
                val started = System.nanoTime()
                socket.send(DatagramPacket(query, query.size, address, port))
                val buffer = ByteArray(4096)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val reply = DnsWire.parseReply(id, packet.data.copyOf(packet.length)) ?: return null
                ((System.nanoTime() - started) / 1_000_000L) to reply
            }
        }.getOrNull()

    private fun probeDoh(endpoint: String, timeoutMs: Int): DiscoveredResolver {
        val rtts = mutableListOf<Long>()
        var maxSize = 0
        repeat(2) {
            val id = random.nextInt(65536)
            val query = DnsWire.buildQuery(CONTROL_DOMAIN, id)
            val started = System.nanoTime()
            val reply = runCatching {
                val connection = URL(endpoint).openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.setRequestProperty("Content-Type", "application/dns-message")
                connection.setRequestProperty("Accept", "application/dns-message")
                connection.doOutput = true
                connection.outputStream.use { it.write(query) }
                if (connection.responseCode != 200) return@runCatching null
                connection.inputStream.use { DnsWire.parseReply(id, it.readBytes()) }
            }.getOrNull()
            if (reply != null && reply.rcode == 0) {
                rtts += (System.nanoTime() - started) / 1_000_000L
                maxSize = maxOf(maxSize, reply.sizeBytes)
            }
        }
        return DiscoveredResolver(
            endpoint = endpoint,
            transport = ResolverTransport.DOH,
            answered = rtts.isNotEmpty(),
            medianRttMs = rtts.sorted().getOrNull(rtts.size / 2),
            successRate = rtts.size / 2.0,
            edns = rtts.isNotEmpty(),
            maxAnswerBytes = maxSize,
        )
    }

    private fun probeDot(host: String, timeoutMs: Int): DiscoveredResolver {
        val rtts = mutableListOf<Long>()
        var maxSize = 0
        repeat(2) {
            val id = random.nextInt(65536)
            val query = DnsWire.buildQuery(CONTROL_DOMAIN, id)
            val started = System.nanoTime()
            val reply = runCatching {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                factory.createSocket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(host, 853), timeoutMs)
                    socket.soTimeout = timeoutMs
                    val out = socket.getOutputStream()
                    out.write(byteArrayOf((query.size ushr 8).toByte(), query.size.toByte()))
                    out.write(query)
                    out.flush()
                    val input = socket.getInputStream()
                    val lengthBytes = ByteArray(2)
                    if (input.read(lengthBytes) != 2) return@runCatching null
                    val length = ((lengthBytes[0].toInt() and 255) shl 8) or (lengthBytes[1].toInt() and 255)
                    if (length !in 12..65535) return@runCatching null
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val chunk = input.read(body, read, length - read)
                        if (chunk < 0) return@runCatching null
                        read += chunk
                    }
                    DnsWire.parseReply(id, body)
                }
            }.getOrNull()
            if (reply != null && reply.rcode == 0) {
                rtts += (System.nanoTime() - started) / 1_000_000L
                maxSize = maxOf(maxSize, reply.sizeBytes)
            }
        }
        return DiscoveredResolver(
            endpoint = "$host:853",
            transport = ResolverTransport.DOT,
            answered = rtts.isNotEmpty(),
            medianRttMs = rtts.sorted().getOrNull(rtts.size / 2),
            successRate = rtts.size / 2.0,
            edns = rtts.isNotEmpty(),
            maxAnswerBytes = maxSize,
        )
    }

    /** Persists the ranked healthy UDP resolvers for this network. */
    suspend fun remember(context: Context, results: List<DiscoveredResolver>) = withContext(Dispatchers.IO) {
        val healthy = rank(results).filter { it.healthy && it.transport == ResolverTransport.UDP }
        val array = JsonArray()
        healthy.forEach { resolver ->
            array.add(JsonObject().apply {
                addProperty("endpoint", resolver.endpoint)
                addProperty("rtt", resolver.medianRttMs ?: -1L)
                addProperty("edns", resolver.edns)
                addProperty("size", resolver.maxAnswerBytes)
            })
        }
        val root = JsonObject().apply {
            addProperty("at", System.currentTimeMillis())
            add("resolvers", array)
        }
        MmkvManager.encodeSettings(STORE_PREFIX + networkFingerprint(context), root.toString())
    }

    private const val PROVEN_PREFIX = "omni_dns_tunnel_proven_"

    private fun provenKey(context: Context, engineId: String, domain: String): String {
        val material = networkFingerprint(context) + "|" + engineId + "|" +
            domain.trim().lowercase().removeSuffix(".")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return PROVEN_PREFIX + digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    /**
     * Remembers resolvers that were *proven* against this exact engine+domain
     * on this network: real tunnel traffic (and exit IP) came back through
     * each one alone. This is a stronger record than [remember], which only
     * proves a resolver answers ordinary DNS.
     */
    fun rememberProven(
        context: Context,
        engineId: String,
        domain: String,
        proven: List<Pair<String, String?>>,
    ) {
        if (proven.isEmpty()) return
        val array = JsonArray()
        proven.forEach { (endpoint, exitIp) ->
            array.add(JsonObject().apply {
                addProperty("endpoint", endpoint)
                exitIp?.let { addProperty("exitIp", it) }
            })
        }
        val root = JsonObject().apply {
            addProperty("at", System.currentTimeMillis())
            add("resolvers", array)
        }
        MmkvManager.encodeSettings(provenKey(context, engineId, domain), root.toString())
    }

    /** Proven endpoints for this engine+domain on this network, best first. */
    fun provenResolvers(context: Context, engineId: String, domain: String): List<String> =
        runCatching {
            val raw = MmkvManager.decodeSettingsString(provenKey(context, engineId, domain))
                ?: return emptyList()
            val root = JsonParser.parseString(raw).asJsonObject
            val at = root.get("at")?.asLong ?: return emptyList()
            if (System.currentTimeMillis() - at > STORE_MAX_AGE_MS) return emptyList()
            root.getAsJsonArray("resolvers")?.mapNotNull {
                it.asJsonObject.get("endpoint")?.asString
            } ?: emptyList()
        }.getOrDefault(emptyList())

    /** Remembered healthy UDP endpoints for this network, best first. */
    fun remembered(context: Context): List<String> = runCatching {
        val raw = MmkvManager.decodeSettingsString(STORE_PREFIX + networkFingerprint(context))
            ?: return emptyList()
        val root = JsonParser.parseString(raw).asJsonObject
        val at = root.get("at")?.asLong ?: return emptyList()
        if (System.currentTimeMillis() - at > STORE_MAX_AGE_MS) return emptyList()
        root.getAsJsonArray("resolvers")?.mapNotNull {
            it.asJsonObject.get("endpoint")?.asString
        } ?: emptyList()
    }.getOrDefault(emptyList())
}
