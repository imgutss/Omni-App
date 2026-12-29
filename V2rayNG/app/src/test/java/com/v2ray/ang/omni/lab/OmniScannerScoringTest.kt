package com.v2ray.ang.omni.lab

import com.v2ray.ang.omni.dns.OmniDnsTransport
import com.v2ray.ang.omni.dns.OmniDnsTransportResult
import com.v2ray.ang.omni.dns.bestOmniDnsTransport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OmniScannerScoringTest {
    @Test
    fun deadEndpointGetsNoScoreAndFastProvenEndpointScoresHigh() {
        assertNull(omniEndpointScore(OmniLatencyStats(emptyList(), 3, 0)))
        val fast = omniEndpointScore(
            OmniLatencyStats(listOf(28, 30, 32), 3, 3),
            setOf(OmniProbeLayer.TCP, OmniProbeLayer.TLS, OmniProbeLayer.HTTP, OmniProbeLayer.PROOF),
            downloadMbps = 40.0,
        )
        val slowLossy = omniEndpointScore(
            OmniLatencyStats(listOf(700), 4, 1),
            setOf(OmniProbeLayer.TCP),
            downloadMbps = 0.5,
        )
        assertNotNull(fast)
        assertNotNull(slowLossy)
        assertTrue(fast!! > 85, "fast=$fast")
        assertTrue(slowLossy!! < 40, "slowLossy=$slowLossy")
        assertEquals("A", omniScoreGrade(fast))
    }

    @Test
    fun unmeasuredDownloadNeitherRewardsNorPunishes() {
        val stats = OmniLatencyStats(listOf(50, 52, 48), 3, 3)
        val without = omniEndpointScore(stats, setOf(OmniProbeLayer.TCP, OmniProbeLayer.HTTP))!!
        val withSlow = omniEndpointScore(stats, setOf(OmniProbeLayer.TCP, OmniProbeLayer.HTTP), 0.2)!!
        val withFast = omniEndpointScore(stats, setOf(OmniProbeLayer.TCP, OmniProbeLayer.HTTP), 60.0)!!
        assertTrue(withSlow < without && without < withFast)
    }

    @Test
    fun traceParsingOnlyAcceptsRealTraceFields() {
        val info = parseOmniTrace("fl=1\nip=203.0.113.7\nloc=DE\ncolo=FRA\nwarp=on\n")
        assertEquals("DE", info?.country)
        assertEquals("FRA", info?.colo)
        assertEquals("on", info?.warp)
        assertNull(parseOmniTrace("<html>not a trace</html>"))
        assertNull(parseOmniTrace("loc=TOOLONG\n"))
    }

    @Test
    fun poisoningVerdictNeedsAReferenceAndFlagsContradictions() {
        val reference = setOf("93.184.216.34")
        assertEquals(
            OmniDnsTrust.TRUSTED,
            omniDnsTrustVerdict(0, setOf("93.184.216.34", "93.184.216.35"), reference),
        )
        assertEquals(
            OmniDnsTrust.SUSPECT_POISONED,
            omniDnsTrustVerdict(0, setOf("10.10.34.36"), reference),
        )
        assertEquals(
            OmniDnsTrust.SUSPECT_POISONED,
            omniDnsTrustVerdict(3, emptySet(), reference),
        )
        assertEquals(OmniDnsTrust.UNKNOWN, omniDnsTrustVerdict(0, setOf("1.2.3.4"), null))
        assertEquals(OmniDnsTrust.UNKNOWN, omniDnsTrustVerdict(0, setOf("1.2.3.4"), emptySet()))
        assertEquals(OmniDnsTrust.BLOCKED, omniDnsTrustVerdict(null, emptySet(), reference))
    }

    @Test
    fun suspectResolverScoresBelowIdenticalTrustedOne() {
        val stats = OmniLatencyStats(listOf(20, 22, 21), 3, 3)
        val trusted = omniDnsResolverScore(stats, OmniDnsTrust.TRUSTED)!!
        val suspect = omniDnsResolverScore(stats, OmniDnsTrust.SUSPECT_POISONED)!!
        val unknown = omniDnsResolverScore(stats, OmniDnsTrust.UNKNOWN)!!
        assertTrue(suspect < unknown && unknown <= trusted)
    }

    @Test
    fun dnsAnswerParserReadsCompressedAAndAaaaRecords() {
        val packet = buildResponse()
        val parsed = parseOmniDnsAnswers(packet)
        assertEquals(0, parsed?.rcode)
        assertEquals(setOf("93.184.216.34", "2606:2800:220:1:248:1893:25c8:1946"), parsed?.addresses)
        assertNull(parseOmniDnsAnswers(byteArrayOf(1, 2, 3)))
        val query = packet.copyOf().also { it[2] = 0x01 }
        assertNull(parseOmniDnsAnswers(query))
    }

    @Test
    fun rememberedEndpointsMergePerNetworkAndStayBounded() {
        val existing = listOf(
            OmniRememberedEndpoint("net-a", "1.1.1.1:443", 80, 40, 100, 2),
            OmniRememberedEndpoint("net-b", "8.8.8.8:443", 70, 60, 100, 1),
        )
        val fresh = listOf(
            OmniRememberedEndpoint("net-a", "1.1.1.1:443", 55, 120, 200, 1),
            OmniRememberedEndpoint("net-a", "1.0.0.1:443", 90, 30, 200, 1),
        )
        val merged = mergeOmniRemembered(existing, fresh, perNetworkLimit = 1)
        // net-a keeps only its best (the fresh 90), net-b is untouched.
        assertEquals(setOf("1.0.0.1:443", "8.8.8.8:443"), merged.map { it.endpointId }.toSet())
        val unbounded = mergeOmniRemembered(existing, fresh)
        val remeasured = unbounded.single { it.endpointId == "1.1.1.1:443" }
        assertEquals(55, remeasured.score) // newest measurement wins
        assertEquals(3, remeasured.observations)
        assertEquals(
            listOf("1.0.0.1:443", "1.1.1.1:443"),
            bestOmniRemembered(unbounded, "net-a").map { it.endpointId },
        )
        assertEquals(unbounded.toSet(), decodeOmniRemembered(encodeOmniRemembered(unbounded)).toSet())
        assertTrue(decodeOmniRemembered("garbage\n\n").isEmpty())
    }

    @Test
    fun bestTransportPrefersWorkingEncryptedOnTies() {
        val plain = OmniDnsTransportResult(
            "1.1.1.1", OmniDnsTransport.PLAIN,
            OmniLatencyStats(listOf(20, 20), 2, 2), endpoint = "1.1.1.1:53",
        )
        val doh = OmniDnsTransportResult(
            "1.1.1.1", OmniDnsTransport.DOH,
            OmniLatencyStats(listOf(20, 20), 2, 2), endpoint = "https://cloudflare-dns.com/dns-query",
        )
        val deadDot = OmniDnsTransportResult(
            "1.1.1.1", OmniDnsTransport.DOT,
            OmniLatencyStats(emptyList(), 2, 0), endpoint = "1.1.1.1:853",
        )
        assertEquals(OmniDnsTransport.DOH, bestOmniDnsTransport(listOf(plain, doh, deadDot))?.transport)
        assertNull(bestOmniDnsTransport(listOf(deadDot)))
    }

    private fun buildResponse(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write((value ushr 8) and 0xff)
            out.write(value and 0xff)
        }
        u16(0x1234); u16(0x8180); u16(1); u16(2); u16(0); u16(0)
        // question: example.com A IN
        out.write(7); out.write("example".toByteArray())
        out.write(3); out.write("com".toByteArray())
        out.write(0); u16(1); u16(1)
        // answer 1: pointer to question name, A 93.184.216.34
        u16(0xc00c); u16(1); u16(1); u16(0); u16(300); u16(4)
        out.write(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        // answer 2: pointer, AAAA 2606:2800:0220:0001:0248:1893:25c8:1946
        u16(0xc00c); u16(28); u16(1); u16(0); u16(300); u16(16)
        listOf(0x2606, 0x2800, 0x0220, 0x0001, 0x0248, 0x1893, 0x25c8, 0x1946).forEach { u16(it) }
        return out.toByteArray()
    }
}
