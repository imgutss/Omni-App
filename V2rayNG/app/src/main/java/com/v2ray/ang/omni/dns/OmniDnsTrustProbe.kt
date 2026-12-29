package com.v2ray.ang.omni.dns

import com.v2ray.ang.omni.lab.OmniLatencyStats
import com.v2ray.ang.omni.lab.parseOmniDnsAnswers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class OmniDnsTransport { PLAIN, DOT, DOH }

/** One measured transport attempt against one resolver; null stats means it did not answer. */
data class OmniDnsTransportResult(
    val resolverHost: String,
    val transport: OmniDnsTransport,
    val stats: OmniLatencyStats,
    val answers: Set<String> = emptySet(),
    val endpoint: String,
) {
    val working: Boolean get() = stats.succeeded > 0
}

/**
 * DoH endpoints whose hostname certificate is publicly known for a resolver
 * IP. A random scanned IP cannot be DoH-tested honestly (its certificate
 * would not name it), so DoH is only measured for these, and the UI says so.
 */
val OMNI_KNOWN_DOH: Map<String, String> = mapOf(
    "1.1.1.1" to "https://cloudflare-dns.com/dns-query",
    "1.0.0.1" to "https://cloudflare-dns.com/dns-query",
    "8.8.8.8" to "https://dns.google/dns-query",
    "8.8.4.4" to "https://dns.google/dns-query",
    "9.9.9.9" to "https://dns.quad9.net/dns-query",
    "149.112.112.112" to "https://dns.quad9.net/dns-query",
)

/** Picks the best measured transport: working first, then loss, then median; encrypted wins ties. */
fun bestOmniDnsTransport(results: List<OmniDnsTransportResult>): OmniDnsTransportResult? =
    results.filter { it.working }.minWithOrNull(
        compareByDescending<OmniDnsTransportResult> { it.stats.successRate }
            .thenBy { it.stats.medianMs ?: Long.MAX_VALUE }
            .thenBy { it.stats.jitterMs ?: Long.MAX_VALUE }
            .thenBy { if (it.transport == OmniDnsTransport.PLAIN) 1 else 0 }
            .thenBy { it.endpoint },
    )

/**
 * Trusted-reference and encrypted-transport measurements. The reference
 * answer comes from a real DoH query (Cloudflare, then Google) over HTTPS;
 * if both fail there is no reference and poisoning stays UNKNOWN.
 */
class OmniDnsTrustProbe(private val random: SecureRandom = SecureRandom()) {

    suspend fun referenceAnswers(domain: String, timeoutMs: Int): Set<String>? =
        withContext(Dispatchers.IO) {
            for (endpoint in listOf("https://cloudflare-dns.com/dns-query", "https://dns.google/dns-query")) {
                val answers = runCatching { dohQuery(endpoint, domain, timeoutMs) }.getOrNull()
                if (!answers.isNullOrEmpty()) return@withContext answers
            }
            null
        }

    suspend fun probeDot(host: String, domain: String, samples: Int, timeoutMs: Int): OmniDnsTransportResult =
        withContext(Dispatchers.IO) {
            val latencies = ArrayList<Long?>(samples)
            var answers: Set<String> = emptySet()
            repeat(samples) {
                val started = System.nanoTime()
                val result = runCatching { dotQuery(host, domain, timeoutMs) }.getOrNull()
                if (result != null && result.first == 0) {
                    latencies += ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                    if (result.second.isNotEmpty()) answers = result.second
                } else {
                    latencies += null
                }
            }
            OmniDnsTransportResult(
                host, OmniDnsTransport.DOT,
                OmniLatencyStats.from(latencies, samples), answers, "$host:853",
            )
        }

    suspend fun probeDoh(host: String, domain: String, samples: Int, timeoutMs: Int): OmniDnsTransportResult? {
        val endpoint = OMNI_KNOWN_DOH[host] ?: return null
        return withContext(Dispatchers.IO) {
            val latencies = ArrayList<Long?>(samples)
            var answers: Set<String> = emptySet()
            repeat(samples) {
                val started = System.nanoTime()
                val result = runCatching { dohQuery(endpoint, domain, timeoutMs) }.getOrNull()
                if (!result.isNullOrEmpty()) {
                    latencies += ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                    answers = result
                } else {
                    latencies += null
                }
            }
            OmniDnsTransportResult(
                host, OmniDnsTransport.DOH,
                OmniLatencyStats.from(latencies, samples), answers, endpoint,
            )
        }
    }

    /** RFC 8484 wire-format GET; returns the A/AAAA answers the server really sent. */
    private fun dohQuery(endpoint: String, domain: String, timeoutMs: Int): Set<String>? {
        val query = buildDnsQuery(domain, random.nextInt(65536))
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(query)
        val connection = URL("$endpoint?dns=$encoded").openConnection()
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.setRequestProperty("Accept", "application/dns-message")
        val body = connection.getInputStream().use { it.readBytes() }
        val parsed = parseOmniDnsAnswers(body) ?: return null
        return if (parsed.rcode == 0) parsed.addresses else null
    }

    /** RFC 7858 DNS-over-TLS: two-byte length prefix, then the wire message. */
    private fun dotQuery(host: String, domain: String, timeoutMs: Int): Pair<Int, Set<String>>? {
        val query = buildDnsQuery(domain, random.nextInt(65536))
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(host, 853), timeoutMs)
            raw.soTimeout = timeoutMs
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(raw, host, 853, true) as SSLSocket
            tls.soTimeout = timeoutMs
            val parameters: SSLParameters = tls.sslParameters
            parameters.endpointIdentificationAlgorithm = "HTTPS"
            tls.sslParameters = parameters
            tls.startHandshake()
            tls.use { socket ->
                val output = socket.getOutputStream()
                output.write((query.size ushr 8) and 0xff)
                output.write(query.size and 0xff)
                output.write(query)
                output.flush()
                val input = DataInputStream(socket.getInputStream())
                val length = input.readUnsignedShort()
                if (length !in 12..65_535) return null
                val response = ByteArray(length)
                input.readFully(response)
                if (!validDnsResponse(query, response)) return null
                val parsed = parseOmniDnsAnswers(response) ?: return null
                return parsed.rcode to parsed.addresses
            }
        } catch (_: Exception) {
            runCatching { raw.close() }
            return null
        }
    }
}
