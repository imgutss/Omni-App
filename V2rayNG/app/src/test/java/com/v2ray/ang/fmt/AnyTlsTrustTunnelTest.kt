package com.v2ray.ang.fmt

import com.google.gson.JsonParser
import com.v2ray.ang.core.QuicCore
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnyTlsTrustTunnelTest {

    @Test
    fun wireguardJunkParametersAreRefusedNotConverted() {
        // Junk-obfuscation parameters: refused outright, never silently
        // imported as plain WireGuard.
        assertNull(
            WireguardFmt.parse(
                "wireguard://key@example.com:51820?publickey=pub&address=10.0.0.2/32&jc=4&jmin=40",
            ),
        )
        assertNull(
            WireguardFmt.parseWireguardConfFile(
                "[Interface]\nPrivateKey = key\nAddress = 10.0.0.2/32\nJc = 4\n" +
                    "[Peer]\nPublicKey = pub\nEndpoint = example.com:51820",
            ),
        )
        assertTrue(RetiredProtocol.hasJunkParametersConf("[Interface]\nJc = 4"))
        assertFalse(RetiredProtocol.hasJunkParametersConf("[Interface]\nMTU = 1280"))
    }

    @Test
    fun anyTlsRoundTripAndConfig() {
        val config = AnyTlsFmt.parse("anytls://secret@example.com:443?sni=example.com&insecure=1#node")
        assertNotNull(config)
        config!!
        assertEquals(EConfigType.ANYTLS, config.configType)
        assertEquals("secret", config.password)
        assertEquals(true, config.insecure)
        val reparsed = AnyTlsFmt.parse(AnyTlsFmt.toUri(config))
        assertEquals("secret", reparsed!!.password)
        assertEquals("example.com", reparsed.sni)

        assertNull(QuicCore.normalize(config))
        val root = JsonParser.parseString(QuicCore.of(config).configText("@p")).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("anytls", outbound.get("type").asString)
        assertEquals("secret", outbound.get("password").asString)
        assertEquals("@p", outbound.get("protect_path").asString)
    }

    @Test
    fun trustTunnelRoundTripAndConfig() {
        val config = TrustTunnelFmt.parse(
            "trusttunnel://user:pass@example.com:443?sni=example.com&quic=1&quic_congestion_control=bbr#tt"
        )
        assertNotNull(config)
        config!!
        assertEquals(EConfigType.TRUSTTUNNEL, config.configType)
        assertEquals("user", config.username)
        assertEquals("pass", config.password)
        val reparsed = TrustTunnelFmt.parse(TrustTunnelFmt.toUri(config))
        assertEquals("user", reparsed!!.username)
        assertEquals("pass", reparsed.password)

        assertNull(QuicCore.normalize(config))
        val root = JsonParser.parseString(QuicCore.of(config).configText("@p")).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("trusttunnel", outbound.get("type").asString)
        assertEquals(true, outbound.get("quic").asBoolean)
        assertEquals("bbr", outbound.get("quic_congestion_control").asString)
    }

    @Test
    fun singBoxImportMapsNewTypes() {
        val json = """
            {"outbounds":[
              {"type":"anytls","tag":"a","server":"example.com","server_port":443,"password":"secret",
               "tls":{"enabled":true,"server_name":"example.com"}},
              {"type":"trusttunnel","tag":"t","server":"example.com","server_port":443,
               "username":"user","password":"pass","quic":true,
               "tls":{"enabled":true,"server_name":"example.com"}}
            ],"endpoints":[
              {"type":"wireguard","tag":"w","address":["10.8.1.2/32"],"private_key":"cHJpdmF0ZQ==",
               "jc":4,"jmin":40,"jmax":70,
               "peers":[{"address":"example.com","port":51820,"public_key":"cHVibGlj"}]}
            ]}
        """.trimIndent()
        val profiles = SingBoxFmt.parse(json)
        // The junk-carrying WireGuard endpoint is skipped, not converted.
        assertEquals(2, profiles.size)
        assertEquals(EConfigType.ANYTLS, profiles[0].configType)
        assertEquals(EConfigType.TRUSTTUNNEL, profiles[1].configType)
    }

    @Test
    fun clashImportSkipsJunkWireguardAndMapsAnyTls() {
        val yaml = """
            proxies:
              - name: junk-node
                type: wireguard
                server: example.com
                port: 51820
                ip: 10.8.1.2/32
                private-key: cHJpdmF0ZQ==
                public-key: cHVibGlj
                custom-wg-option:
                  jc: 4
                  jmin: 40
                  jmax: 70
              - name: anytls-node
                type: anytls
                server: example.com
                port: 443
                password: secret
                sni: example.com
        """.trimIndent()
        val profiles = ClashFmt.parse(yaml)
        // The junk-carrying WireGuard proxy is skipped, not converted.
        assertEquals(1, profiles.size)
        assertEquals(EConfigType.ANYTLS, profiles[0].configType)
    }
}
