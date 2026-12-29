package com.v2ray.ang.core

import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuicCoreTest {

    private fun tuic() = ProfileItem.create(EConfigType.TUIC).apply {
        server = "example.com"
        serverPort = "443"
        username = "8f7a1c2e-0b3d-4e5f-9a6b-1c2d3e4f5a6b"
        password = "secret"
        sni = "example.com"
        alpn = "h3"
    }

    private fun shadowquic() = ProfileItem.create(EConfigType.SHADOWQUIC).apply {
        server = "example.com"
        serverPort = "443"
        username = "user"
        password = "pass"
        sni = "example.com"
    }

    @Test
    fun shadowquicSupportsAbstractProtectAddress() {
        assertTrue(QuicCore.of(shadowquic()).configText("@omni-test")
            .contains("protect-path: \"@omni-test\""))
    }

    @Test
    fun engineMapping() {
        assertEquals(QuicCore.Engine.SING_BOX, QuicCore.engineOf(EConfigType.TUIC))
        assertEquals(QuicCore.Engine.NAIVE, QuicCore.engineOf(EConfigType.NAIVE))
        assertEquals(QuicCore.Engine.SHADOW_QUIC, QuicCore.engineOf(EConfigType.SHADOWQUIC))
        assertNull(QuicCore.engineOf(EConfigType.VLESS))
        assertTrue(QuicCore.isQuicType(EConfigType.TUIC))
        assertFalse(QuicCore.isQuicType(EConfigType.WIREGUARD))
    }

    @Test
    fun normalizeRejectsMissingFields() {
        assertEquals(QuicCore.Problem.SERVER_MISSING, QuicCore.normalize(tuic().apply { server = "" }))
        assertEquals(QuicCore.Problem.PORT_INVALID, QuicCore.normalize(tuic().apply { serverPort = "abc" }))
        assertEquals(QuicCore.Problem.CREDENTIALS_MISSING, QuicCore.normalize(tuic().apply { password = "" }))
        assertEquals(QuicCore.Problem.PARAMS_INVALID, QuicCore.normalize(tuic().apply { tuicParameters = "not json" }))
        assertNull(QuicCore.normalize(tuic()))
        assertNull(QuicCore.normalize(shadowquic()))
    }

    @Test
    fun tuicConfigIsValidSingBoxJson() {
        val core = QuicCore.of(tuic())
        val root = JsonParser.parseString(core.configText("/data/protect.sock")).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("tuic", outbound.get("type").asString)
        assertEquals("example.com", outbound.get("server").asString)
        assertEquals(443, outbound.get("server_port").asInt)
        assertEquals("8f7a1c2e-0b3d-4e5f-9a6b-1c2d3e4f5a6b", outbound.get("uuid").asString)
        assertEquals("bbr", outbound.get("congestion_control").asString)
        assertEquals("/data/protect.sock", outbound.get("protect_path").asString)
        assertEquals("quic-out", root.getAsJsonObject("route").get("final").asString)
        val inbound = root.getAsJsonArray("inbounds")[0].asJsonObject
        assertEquals(QuicCore.DEFAULT_SOCKS_PORT, inbound.get("listen_port").asInt)
    }

    @Test
    fun shadowquicConfigIsGamingYaml() {
        val core = QuicCore.of(shadowquic())
        val yaml = core.configText("/data/protect.sock")
        assertTrue(yaml.contains("type: shadowquic"))
        assertTrue(yaml.contains("type: socks"))
        assertTrue(yaml.contains("over-stream: false"))
        assertTrue(yaml.contains("congestion-control: bbr"))
        assertTrue(yaml.contains("keep-alive-interval: 10000"))
        assertTrue(yaml.contains("protect-path: \"/data/protect.sock\""))
        assertTrue(yaml.contains("default-outbound: quic-out"))
    }

    private fun vlessXhttpReality() = ProfileItem.create(EConfigType.VLESS).apply {
        server = "example.com"
        serverPort = "443"
        password = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        method = "none"
        network = "xhttp"
        security = "reality"
        sni = "www.example.com"
        host = "cdn.example.com"
        path = "/xhttp"
        xhttpMode = "stream-one"
        xhttpExtra = """{"xPaddingBytes":"100-1000","sessionIDPlacement":"header","xmux":{"maxConcurrency":"16-32","hKeepAlivePeriod":15},"unknownKey":1}"""
        publicKey = "pbk"
        shortId = "sid"
        fingerPrint = "chrome"
        alpn = "h2"
    }

    @Test
    fun vlessXhttpRealityRidesSingBoxSidecar() {
        val profile = vlessXhttpReality()
        assertTrue(QuicCore.isVlessXhttpReality(profile))
        assertTrue(QuicCore.usesSidecar(profile))
        assertEquals(QuicCore.Engine.SING_BOX, QuicCore.engineOf(profile))
        // Every other VLESS combination stays on Xray.
        assertFalse(QuicCore.usesSidecar(profile.copy().apply { security = "tls" }))
        assertFalse(QuicCore.usesSidecar(profile.copy().apply { network = "tcp" }))
        assertNull(QuicCore.normalize(profile))
        assertEquals(
            QuicCore.Problem.KEYS_MISSING,
            QuicCore.normalize(profile.copy().apply { publicKey = "" }),
        )
        assertEquals(
            QuicCore.Problem.CREDENTIALS_MISSING,
            QuicCore.normalize(profile.copy().apply { password = "" }),
        )
        assertEquals(
            QuicCore.Problem.PARAMS_INVALID,
            QuicCore.normalize(profile.copy().apply { xhttpMode = "bogus" }),
        )
        assertEquals(
            QuicCore.Problem.PARAMS_INVALID,
            QuicCore.normalize(profile.copy().apply { xhttpExtra = "not json" }),
        )
    }

    @Test
    fun vlessXhttpRealityConfigIsValidSingBoxJson() {
        val core = QuicCore.of(vlessXhttpReality())
        val root = JsonParser.parseString(core.configText("@omni-protect")).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("vless", outbound.get("type").asString)
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", outbound.get("uuid").asString)
        assertEquals("@omni-protect", outbound.get("protect_path").asString)
        val tls = outbound.getAsJsonObject("tls")
        assertEquals("www.example.com", tls.get("server_name").asString)
        assertEquals("chrome", tls.getAsJsonObject("utls").get("fingerprint").asString)
        val reality = tls.getAsJsonObject("reality")
        assertTrue(reality.get("enabled").asBoolean)
        assertEquals("pbk", reality.get("public_key").asString)
        assertEquals("sid", reality.get("short_id").asString)
        val transport = outbound.getAsJsonObject("transport")
        assertEquals("xhttp", transport.get("type").asString)
        assertEquals("cdn.example.com", transport.get("host").asString)
        assertEquals("/xhttp", transport.get("path").asString)
        assertEquals("stream-one", transport.get("mode").asString)
        // Xray extra keys are translated to sing-box snake_case; unknown keys drop.
        assertEquals("100-1000", transport.get("x_padding_bytes").asString)
        assertEquals("header", transport.get("session_placement").asString)
        assertEquals(
            "16-32",
            transport.getAsJsonObject("xmux").get("max_concurrency").asString,
        )
        assertEquals(
            15,
            transport.getAsJsonObject("xmux").get("h_keep_alive_period").asInt,
        )
        assertFalse(transport.has("unknownKey"))
        assertFalse(transport.has("xPaddingBytes"))
    }

    @Test
    fun redactHidesSecrets() {
        val core = QuicCore.of(tuic())
        val redacted = core.redact("connecting with secret and 8f7a1c2e-0b3d-4e5f-9a6b-1c2d3e4f5a6b")
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("8f7a1c2e"))
    }

    @Test
    fun addressesGetPrefixes() {
        assertEquals(listOf("10.0.0.2/32", "fd00::2/128"), QuicCore.addressesOf("10.0.0.2, fd00::2"))
        assertEquals(listOf("10.0.0.2/24"), QuicCore.addressesOf("10.0.0.2/24"))
    }
}
