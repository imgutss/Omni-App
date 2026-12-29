package com.v2ray.ang.omni

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OmniNodeSafetyTest {

    private fun fields(
        type: String,
        server: String? = "example.com",
        security: String? = null,
        method: String? = null,
        insecure: Boolean? = null,
        pinnedCA256: String? = null,
        publicKey: String? = null,
        sni: String? = null,
    ) = OmniNodeFields(type, server, security, method, insecure, pinnedCA256, publicKey, sni)

    @Test
    fun allowInsecureWithoutPinIsHighRiskButPinnedIsNot() {
        val unpinned = OmniNodeSafety.inspect(fields("VLESS", security = "tls", insecure = true))
        assertTrue(OmniNodeIssue.ALLOW_INSECURE in unpinned.issues)
        assertEquals(OmniNodeRisk.HIGH, unpinned.risk)

        val pinned = OmniNodeSafety.inspect(
            fields("VLESS", security = "tls", insecure = true, pinnedCA256 = "abc123")
        )
        assertFalse(OmniNodeIssue.ALLOW_INSECURE in pinned.issues)
    }

    @Test
    fun vlessWithoutTlsOrRealityIsFlagged() {
        val verdict = OmniNodeSafety.inspect(fields("VLESS", security = "none"))
        assertTrue(OmniNodeIssue.NO_TRANSPORT_SECURITY in verdict.issues)

        val reality = OmniNodeSafety.inspect(fields("VLESS", security = "reality", publicKey = "key"))
        assertFalse(reality.unsafe)
    }

    @Test
    fun noneEncryptionIsFlaggedForVmessAndShadowsocks() {
        assertTrue(
            OmniNodeIssue.NO_ENCRYPTION in
                OmniNodeSafety.inspect(fields("VMESS", security = "tls", method = "none")).issues
        )
        assertTrue(
            OmniNodeIssue.NO_ENCRYPTION in
                OmniNodeSafety.inspect(fields("SHADOWSOCKS", method = "plain")).issues
        )
        assertFalse(
            OmniNodeSafety.inspect(fields("SHADOWSOCKS", method = "aes-256-gcm")).unsafe
        )
    }

    @Test
    fun plaintextProxyToPublicServerIsFlaggedButLoopbackIsNot() {
        assertTrue(
            OmniNodeIssue.PLAINTEXT_PROXY in
                OmniNodeSafety.inspect(fields("SOCKS", server = "203.0.113.7")).issues
        )
        // The Firefox account row is a loopback SOCKS hop to the on-phone engine.
        assertFalse(OmniNodeSafety.inspect(fields("SOCKS", server = "127.0.0.1")).unsafe)
    }

    @Test
    fun realityWithoutKeyAndTlsIpWithoutSniAreWarnings() {
        val reality = OmniNodeSafety.inspect(fields("VLESS", security = "reality"))
        assertTrue(OmniNodeIssue.REALITY_WITHOUT_KEY in reality.issues)
        assertEquals(OmniNodeRisk.WARN, reality.risk)

        val tlsIp = OmniNodeSafety.inspect(fields("TROJAN", server = "203.0.113.7", security = "tls"))
        assertTrue(OmniNodeIssue.TLS_IP_WITHOUT_SNI in tlsIp.issues)
    }
}
