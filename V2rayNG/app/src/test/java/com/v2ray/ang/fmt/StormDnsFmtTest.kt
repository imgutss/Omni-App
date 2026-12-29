package com.v2ray.ang.fmt

import com.google.gson.JsonObject
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class StormDnsFmtTest {

    private fun envelope(
        engine: String?,
        server: JsonObject,
        resolvers: List<String>? = listOf("192.0.2.1", "198.51.100.2:5353"),
        extra: JsonObject.() -> Unit = {},
    ): String {
        val profile = JsonObject().apply {
            addProperty("id", "synthetic-storm")
            addProperty("name", "Synthetic Storm")
            engine?.let { addProperty("engine", it) }
            add("server", server)
            resolvers?.let { add("resolvers", WhiteDnsProfileFmt.strings(it)) }
            extra()
        }
        return WhiteDnsProfileFmt.toPayload(profile)
    }

    private fun server(): JsonObject = JsonObject().apply {
        addProperty("domain", "storm.tunnel.example")
        addProperty("encryption_key", "00112233445566778899aabbccddeeff")
        addProperty("encryption_method", 1)
    }

    @Test
    fun stormDnsEnvelopeImportsOntoMasterDnsEngineWithoutConversion() {
        val profile = MasterDnsFmt.parse("stormdns://" + envelope("stormdns", server()))
        assertNotNull(profile)
        assertEquals(EConfigType.MASTERDNS, profile?.configType)
        assertEquals(MasterDnsFmt.ENGINE_MASTERDNS, profile?.masterDnsEngine)
        assertEquals("storm.tunnel.example", profile?.server)
        assertEquals("192.0.2.1\n198.51.100.2:5353\n", profile?.masterDnsResolvers)
        assertTrue(profile!!.masterDnsConfig!!.contains("00112233445566778899aabbccddeeff"))
    }

    @Test
    fun stormDnsV1PrefixAndMissingEngineAreAccepted() {
        val profile = MasterDnsFmt.parse("stormdns://v1/" + envelope(null, server()))
        assertNotNull(profile)
        assertEquals(MasterDnsFmt.ENGINE_MASTERDNS, profile?.masterDnsEngine)
        assertEquals("Synthetic Storm", profile?.remarks)
    }

    @Test
    fun explicitServerTypeWinsOverScheme() {
        val cotten = MasterDnsFmt.parse(
            "stormdns://" + envelope(null, server()) { addProperty("server_type", "cottendns") },
        )
        assertEquals(MasterDnsFmt.ENGINE_COTTENDNS, cotten?.masterDnsEngine)

        val legacy = MasterDnsFmt.parse(
            "cottendns://" + envelope(null, server()) { addProperty("server_type", "storm") },
        )
        assertEquals(MasterDnsFmt.ENGINE_MASTERDNS, legacy?.masterDnsEngine)
    }

    @Test
    fun envelopeExtrasArePreservedInTheClientDocument() {
        val rich = server().apply {
            add("domains", WhiteDnsProfileFmt.strings(listOf("a.tunnel.example", "b.tunnel.example")))
            addProperty("protocol_type", "SOCKS5")
            addProperty("socks_user", "u1")
            addProperty("socks_pass", "p1")
            addProperty("custom_knob", 7)
        }
        val profile = MasterDnsFmt.parse("stormdns://" + envelope("stormdns", rich))!!
        val doc = profile.masterDnsConfig.orEmpty()
        assertTrue(doc.contains("a.tunnel.example"))
        assertTrue(doc.contains("b.tunnel.example"))
        assertTrue(doc.contains("\"PROTOCOL_TYPE\":\"SOCKS5\""))
        assertTrue(doc.contains("\"SOCKS5_USER\":\"u1\""))
        assertTrue(doc.contains("\"SOCKS5_PASS\":\"p1\""))
        assertTrue(doc.contains("\"CUSTOM_KNOB\":7"))
        // Round trip through Omni's own share form keeps every field.
        val restored = MasterDnsFmt.parse("masterdns://" + MasterDnsFmt.toUri(profile))!!
        assertEquals(doc, restored.masterDnsConfig)
    }

    @Test
    fun rawClientDocumentBase64ImportsUnderStormScheme() {
        val toml = """
            DOMAINS = ["raw.tunnel.example"]
            DATA_ENCRYPTION_METHOD = 1
            ENCRYPTION_KEY = "raw-secret"
        """.trimIndent()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(toml.toByteArray(StandardCharsets.UTF_8))
        val profile = MasterDnsFmt.parse("stormdns://$encoded")
        assertNotNull(profile)
        assertEquals("raw.tunnel.example", profile?.server)
        assertEquals(MasterDnsFmt.ENGINE_MASTERDNS, profile?.masterDnsEngine)
        assertEquals("StormDNS", profile?.remarks)
    }

    @Test
    fun malformedStormLinksAreRejected() {
        assertNull(MasterDnsFmt.parse("stormdns://not-base64!!"))
        assertNull(MasterDnsFmt.parse("stormdns://" + envelope("soar", server())))
        val noKey = JsonObject().apply {
            addProperty("domain", "x.example")
            addProperty("encryption_method", 5)
        }
        assertNull(MasterDnsFmt.parse("stormdns://" + envelope("stormdns", noKey)))
    }

    @Test
    fun slipNetSshExtrasAndTrailingFieldsArePreserved() {
        val key = "f49e4f032b927429e1e0cf825b02cddadef90882e01ac99bb6940f39a2629a3a"
        val fields = MutableList(70) { "" }.also {
            it[0] = "29"; it[1] = "dnstt_ssh"; it[2] = "ssh extra"
            it[3] = "ns.example"; it[4] = "1.1.1.1:53:0"; it[11] = key
            it[14] = "1"; it[15] = "user"; it[16] = "pass"; it[17] = "22"
            it[19] = "127.0.0.1"; it[22] = "udp"
            it[50] = "1"; it[51] = "sni.example"
            it[55] = "1"; it[56] = "/ws"
            it[62] = "future-a"; it[63] = "future-b"
        }
        val uri = "slipnet://" + Base64.getEncoder()
            .encodeToString(fields.joinToString("|").toByteArray(StandardCharsets.UTF_8))
        val profile = SlipNetFmt.parse(uri)!!
        assertEquals("1|sni.example||||1|/ws|||", profile.dnsttSshExtra)
        assertTrue(profile.dnsttImportExtra!!.startsWith("future-a|future-b"))
        // And they survive Omni's own share form.
        val restored = DnsttFmt.parse("dnstt://" + DnsttFmt.toUri(profile))!!
        assertEquals(profile.dnsttSshExtra, restored.dnsttSshExtra)
        assertEquals(profile.dnsttImportExtra, restored.dnsttImportExtra)
    }
}
