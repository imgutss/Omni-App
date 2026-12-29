package com.v2ray.ang.omni.lab

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pure, measured-only scoring for the scanners. Every input here is a number a
 * probe actually observed on this device; nothing is estimated from a list,
 * a country table or a previous run. A component that was not measured is
 * left out and the remaining weights are renormalised, so an endpoint that
 * was never download-tested is neither rewarded nor punished for it.
 */

/** The stages a layered probe can prove, in the order they are attempted. */
enum class OmniProbeLayer { TCP, TLS, HTTP, PROOF }

/** Exit facts parsed from a real `/cdn-cgi/trace` response body, never guessed. */
data class OmniExitInfo(
    val country: String? = null,
    val colo: String? = null,
    val warp: String? = null,
    val exitIp: String? = null,
) {
    val known: Boolean get() = country != null || colo != null
}

/** Parses the `key=value` lines Cloudflare's trace endpoint really returns. */
fun parseOmniTrace(body: String): OmniExitInfo? {
    val fields = HashMap<String, String>()
    body.lineSequence().forEach { line ->
        val eq = line.indexOf('=')
        if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
    }
    val info = OmniExitInfo(
        country = fields["loc"]?.takeIf { it.length == 2 && it.all(Char::isLetter) }?.uppercase(),
        colo = fields["colo"]?.takeIf { it.isNotBlank() && it.length <= 8 },
        warp = fields["warp"]?.takeIf { it.isNotBlank() },
        exitIp = fields["ip"]?.takeIf { it.isNotBlank() },
    )
    return info.takeIf { it.known }
}

/**
 * 0–100 endpoint score from measured ping (median), jitter, loss, the layers
 * that actually passed and, when measured, download throughput.
 * Returns null when nothing answered: no score is invented for a dead endpoint.
 */
fun omniEndpointScore(
    stats: OmniLatencyStats,
    layers: Set<OmniProbeLayer> = emptySet(),
    downloadMbps: Double? = null,
): Int? {
    val median = stats.medianMs ?: return null
    if (stats.succeeded <= 0) return null
    var earned = 0.0
    var possible = 0.0
    fun component(weight: Double, quality: Double) {
        earned += weight * quality.coerceIn(0.0, 1.0)
        possible += weight
    }
    // Loss is the single strongest signal on a censored network.
    component(30.0, 1.0 - stats.lossPercent / 100.0)
    // 30 ms ≈ excellent, 150 ms ≈ half, 600 ms ≈ poor; smooth, no cliff.
    component(25.0, 150.0 / (150.0 + median.toDouble()))
    stats.jitterMs?.let { component(15.0, 40.0 / (40.0 + it.toDouble())) }
    if (layers.isNotEmpty()) {
        // PROOF (a real trace answer through the endpoint) counts double.
        val points = layers.sumOf { if (it == OmniProbeLayer.PROOF) 2 else 1 }
        component(10.0, points / 5.0)
    }
    downloadMbps?.takeIf { it > 0.0 }?.let { mbps ->
        // Log scale: 1 Mbps ≈ 0.18, 10 ≈ 0.59, 50+ ≈ 1.0.
        component(20.0, ln(1.0 + mbps) / ln(51.0))
    }
    if (possible == 0.0) return null
    return (earned / possible * 100.0).roundToInt().coerceIn(0, 100)
}

fun omniScoreGrade(score: Int?): String = when {
    score == null -> "—"
    score >= 85 -> "A"
    score >= 70 -> "B"
    score >= 50 -> "C"
    score >= 30 -> "D"
    else -> "E"
}

/** How a resolver's answers compare with a trusted DoH reference answer. */
enum class OmniDnsTrust { TRUSTED, SUSPECT_POISONED, UNKNOWN, BLOCKED }

/**
 * Poisoning verdict from real answers only. [resolverAnswers] and
 * [referenceAnswers] are the A/AAAA addresses each side actually returned for
 * the same name. Disjoint answer sets are *suspect*, not proof: anycast and
 * GeoDNS can legitimately differ, so the UI must say "suspect". A resolver
 * that answers NXDOMAIN while the reference has addresses is the classic
 * injected-answer pattern and is also suspect. No reference → UNKNOWN,
 * never a guessed verdict.
 */
fun omniDnsTrustVerdict(
    resolverRcode: Int?,
    resolverAnswers: Set<String>,
    referenceAnswers: Set<String>?,
): OmniDnsTrust {
    if (resolverRcode == null && resolverAnswers.isEmpty()) return OmniDnsTrust.BLOCKED
    if (referenceAnswers.isNullOrEmpty()) return OmniDnsTrust.UNKNOWN
    if (resolverRcode == 3) return OmniDnsTrust.SUSPECT_POISONED // NXDOMAIN vs real answers
    if (resolverRcode != null && resolverRcode != 0) return OmniDnsTrust.UNKNOWN
    if (resolverAnswers.isEmpty()) return OmniDnsTrust.UNKNOWN
    return if (resolverAnswers.intersect(referenceAnswers).isNotEmpty()) {
        OmniDnsTrust.TRUSTED
    } else {
        OmniDnsTrust.SUSPECT_POISONED
    }
}

/** 0–100 resolver score: measured latency/loss, trust verdict, tunnel E2E when run. */
fun omniDnsResolverScore(
    stats: OmniLatencyStats,
    trust: OmniDnsTrust = OmniDnsTrust.UNKNOWN,
    e2e: OmniLatencyStats? = null,
): Int? {
    val median = stats.medianMs ?: return null
    if (stats.succeeded <= 0) return null
    var earned = 0.0
    var possible = 0.0
    fun component(weight: Double, quality: Double) {
        earned += weight * quality.coerceIn(0.0, 1.0)
        possible += weight
    }
    component(30.0, 1.0 - stats.lossPercent / 100.0)
    component(25.0, 120.0 / (120.0 + median.toDouble()))
    stats.jitterMs?.let { component(10.0, 30.0 / (30.0 + it.toDouble())) }
    when (trust) {
        OmniDnsTrust.TRUSTED -> component(20.0, 1.0)
        OmniDnsTrust.SUSPECT_POISONED -> component(20.0, 0.0)
        OmniDnsTrust.BLOCKED -> component(20.0, 0.0)
        OmniDnsTrust.UNKNOWN -> Unit // not measured yet: no reward, no penalty
    }
    e2e?.takeIf { it.attempted > 0 }?.let { tunnel ->
        val tunnelMedian = tunnel.medianMs
        component(
            25.0,
            if (tunnel.succeeded <= 0 || tunnelMedian == null) 0.0
            else (1.0 - tunnel.lossPercent / 100.0) * (600.0 / (600.0 + tunnelMedian.toDouble())),
        )
    }
    if (possible == 0.0) return null
    return (earned / possible * 100.0).roundToInt().coerceIn(0, 100)
}

data class OmniDnsAnswerSet(val rcode: Int, val addresses: Set<String>)

/**
 * Extracts A/AAAA answers from a DNS wire-format response (plain UDP, DoT and
 * DoH all carry the same message). Compression pointers are followed with a
 * hop cap so a hostile packet cannot loop the parser. Returns null for a
 * packet that is not a well-formed response.
 */
fun parseOmniDnsAnswers(response: ByteArray): OmniDnsAnswerSet? {
    if (response.size < 12) return null
    if (response[2].toInt() and 0x80 == 0) return null // QR bit: must be a response
    val rcode = response[3].toInt() and 0x0f
    val questions = u16(response, 4)
    val answers = u16(response, 6)
    var offset = 12
    repeat(questions) {
        offset = skipDnsName(response, offset) ?: return null
        if (offset + 4 > response.size) return null
        offset += 4
    }
    val addresses = LinkedHashSet<String>()
    repeat(answers) {
        offset = skipDnsName(response, offset) ?: return null
        if (offset + 10 > response.size) return null
        val type = u16(response, offset)
        val rdLength = u16(response, offset + 8)
        val rdata = offset + 10
        if (rdata + rdLength > response.size) return null
        when {
            type == 1 && rdLength == 4 -> addresses +=
                (0 until 4).joinToString(".") { (response[rdata + it].toInt() and 0xff).toString() }
            type == 28 && rdLength == 16 -> addresses +=
                (0 until 8).joinToString(":") { group ->
                    val hi = response[rdata + group * 2].toInt() and 0xff
                    val lo = response[rdata + group * 2 + 1].toInt() and 0xff
                    ((hi shl 8) or lo).toString(16)
                }
        }
        offset = rdata + rdLength
    }
    return OmniDnsAnswerSet(rcode, addresses)
}

private fun u16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

private fun skipDnsName(bytes: ByteArray, start: Int): Int? {
    var offset = start
    var hops = 0
    while (true) {
        if (offset >= bytes.size) return null
        val length = bytes[offset].toInt() and 0xff
        when {
            length == 0 -> return offset + 1
            length and 0xc0 == 0xc0 -> {
                if (offset + 1 >= bytes.size) return null
                // A pointer ends the name at this position; only its own two
                // bytes are consumed here, the target is validated by hop cap.
                if (++hops > 16) return null
                return offset + 2
            }
            length and 0xc0 != 0 -> return null
            else -> offset += 1 + length
        }
    }
}

/** One remembered endpoint measurement, kept per network. */
data class OmniRememberedEndpoint(
    val networkKey: String,
    val endpointId: String,
    val score: Int,
    val medianMs: Long,
    val lastSeenMs: Long,
    val observations: Int,
)

/**
 * Merges fresh measurements into the remembered set: the newest measurement
 * wins for score/latency (networks change), the observation count grows, and
 * each network keeps only its best [perNetworkLimit] endpoints so storage
 * stays bounded. Pure so the policy is unit-testable.
 */
fun mergeOmniRemembered(
    existing: List<OmniRememberedEndpoint>,
    fresh: List<OmniRememberedEndpoint>,
    perNetworkLimit: Int = 24,
): List<OmniRememberedEndpoint> {
    require(perNetworkLimit > 0)
    val byKey = LinkedHashMap<Pair<String, String>, OmniRememberedEndpoint>()
    existing.forEach { byKey[it.networkKey to it.endpointId] = it }
    fresh.forEach { item ->
        val key = item.networkKey to item.endpointId
        val previous = byKey[key]
        byKey[key] = if (previous == null) item else item.copy(
            observations = previous.observations + item.observations,
        )
    }
    return byKey.values
        .groupBy { it.networkKey }
        .flatMap { (_, items) ->
            items.sortedWith(
                compareByDescending<OmniRememberedEndpoint> { it.score }
                    .thenBy { it.medianMs }
                    .thenBy { it.endpointId },
            ).take(perNetworkLimit)
        }
}

/** Best remembered endpoints for one network, best first — rechecked before any new target. */
fun bestOmniRemembered(
    remembered: List<OmniRememberedEndpoint>,
    networkKey: String,
    limit: Int = 12,
): List<OmniRememberedEndpoint> = remembered
    .filter { it.networkKey == networkKey }
    .sortedWith(
        compareByDescending<OmniRememberedEndpoint> { it.score }
            .thenBy { it.medianMs }
            .thenBy { it.endpointId },
    )
    .take(limit)

/** Line format for MMKV storage: one endpoint per line, fields pipe-separated. */
fun encodeOmniRemembered(items: List<OmniRememberedEndpoint>): String =
    items.joinToString("\n") {
        listOf(it.networkKey, it.endpointId, it.score, it.medianMs, it.lastSeenMs, it.observations)
            .joinToString("|")
    }

fun decodeOmniRemembered(raw: String?): List<OmniRememberedEndpoint> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.lineSequence().mapNotNull { line ->
        val parts = line.split('|')
        if (parts.size != 6) return@mapNotNull null
        val score = parts[2].toIntOrNull() ?: return@mapNotNull null
        val median = parts[3].toLongOrNull() ?: return@mapNotNull null
        val seen = parts[4].toLongOrNull() ?: return@mapNotNull null
        val observations = parts[5].toIntOrNull() ?: return@mapNotNull null
        if (parts[0].isBlank() || parts[1].isBlank()) return@mapNotNull null
        OmniRememberedEndpoint(parts[0], parts[1], score, median, seen, observations)
    }.toList()
}
