package com.v2ray.ang.omni.engines

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The wire SNI and the certificate name are separate choices: Opera's
 * sec-tunnel.com SNI is DPI-filtered on some networks, so the IP form
 * must send no SNI while the certificate is still verified against the
 * proxy hostname. Older saved upstreams carry no certName and fall back
 * to the hostname form they were saved with.
 */
class UpstreamProxyBridgeTest {

    @Test
    fun ipSniKeepsHostnameCertificateName() {
        val upstream = UpstreamProxyBridge.Upstream(
            host = "203.0.113.7",
            sni = "203.0.113.7",
            certName = "eu0.sec-tunnel.com",
        )
        assertEquals("203.0.113.7", upstream.effectiveSni)
        assertEquals("eu0.sec-tunnel.com", upstream.effectiveCertName)
    }

    @Test
    fun blankCertNameFallsBackToHostnameSni() {
        val upstream = UpstreamProxyBridge.Upstream(
            host = "203.0.113.7",
            sni = "eu0.sec-tunnel.com",
        )
        assertEquals("eu0.sec-tunnel.com", upstream.effectiveCertName)
    }

    @Test
    fun blankEverythingFallsBackToHost() {
        val upstream = UpstreamProxyBridge.Upstream(host = "proxy.example.com")
        assertEquals("proxy.example.com", upstream.effectiveSni)
        assertEquals("proxy.example.com", upstream.effectiveCertName)
    }

    @Test
    fun noSniFormSendsNoSniButKeepsCertificateName() {
        val upstream = UpstreamProxyBridge.Upstream(
            host = "203.0.113.7",
            sni = "eu0.sec-tunnel.com",
            certName = "eu0.sec-tunnel.com",
            noSni = true,
        )
        assertEquals("", upstream.effectiveSni)
        assertEquals("eu0.sec-tunnel.com", upstream.effectiveCertName)
    }

    @Test
    fun noSniCopyOfLegacyUpstreamKeepsSavedNameForCertificate() {
        val legacy = UpstreamProxyBridge.Upstream(
            host = "203.0.113.7",
            sni = "eu0.sec-tunnel.com",
        )
        val primary = legacy.copy(noSni = true)
        assertEquals("", primary.effectiveSni)
        assertEquals("eu0.sec-tunnel.com", primary.effectiveCertName)
    }

    @Test
    fun statusLineParsing() {
        assertEquals(200, UpstreamProxyBridge.parseStatusLine("HTTP/1.1 200 Connection Established"))
        assertEquals(407, UpstreamProxyBridge.parseStatusLine("HTTP/1.1 407 Proxy Authentication Required"))
        assertEquals(204, UpstreamProxyBridge.parseStatusLine("HTTP/1.1 204 No Content"))
        assertEquals(0, UpstreamProxyBridge.parseStatusLine("garbage"))
        assertEquals(0, UpstreamProxyBridge.parseStatusLine(""))
    }

    @Test
    fun failoverOrderPutsLastGoodFirst() {
        val a = UpstreamProxyBridge.Upstream(host = "203.0.113.1", port = 443)
        val b = UpstreamProxyBridge.Upstream(host = "203.0.113.2", port = 443)
        val c = UpstreamProxyBridge.Upstream(host = "203.0.113.3", port = 8443)
        assertEquals(
            listOf(b, a, c),
            UpstreamProxyBridge.orderCandidates(listOf(a, b, c), "203.0.113.2:443"),
        )
        assertEquals(
            listOf(a, b, c),
            UpstreamProxyBridge.orderCandidates(listOf(a, b, c), null),
        )
        assertEquals(
            listOf(a, b, c),
            UpstreamProxyBridge.orderCandidates(listOf(a, b, c), "198.51.100.9:443"),
        )
    }

    @Test
    fun rankedListSurvivesJsonRoundTripAndLegacyShape() {
        val ranked = listOf(
            UpstreamProxyBridge.Upstream(
                host = "203.0.113.1",
                port = 443,
                username = "u",
                password = "p",
                sni = "eu0.sec-tunnel.com",
                certName = "eu0.sec-tunnel.com",
                noSni = true,
            ),
            UpstreamProxyBridge.Upstream(host = "203.0.113.2", port = 8443),
        )
        val parsed = EngineBridgeConfig.parseUpstreamList(
            com.google.gson.Gson().toJson(ranked),
        )
        assertEquals(ranked, parsed)
        // A list saved before certName/noSni existed still parses.
        val legacy = EngineBridgeConfig.parseUpstreamList(
            """[{"host":"203.0.113.9","port":443,"username":"u","password":"p","sni":"eu0.sec-tunnel.com"}]""",
        )
        assertEquals(1, legacy.size)
        assertEquals("eu0.sec-tunnel.com", legacy.single().effectiveCertName)
        assertEquals(emptyList<UpstreamProxyBridge.Upstream>(), EngineBridgeConfig.parseUpstreamList("junk"))
    }
}
