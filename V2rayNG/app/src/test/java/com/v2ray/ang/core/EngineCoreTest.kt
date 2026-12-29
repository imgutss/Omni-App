package com.v2ray.ang.core

import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.EngineFmt
import com.v2ray.ang.fmt.OpenVpnFmt
import com.v2ray.ang.fmt.SingBoxFmt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EngineCoreTest {

    private fun profile(type: EConfigType) = ProfileItem.create(type).apply {
        remarks = "test"
        server = "example.com"
        serverPort = "443"
        username = "user"
        password = "secret-pass"
    }

    @Test
    fun engineChoiceSingBox() {
        val vless = profile(EConfigType.VLESS).apply {
            password = "8f7a1c2e-0b3d-4e5f-9a6b-1c2d3e4f5a6b"
            network = "ws"
            security = "tls"
            sni = "example.com"
            path = "/ws"
            host = "example.com"
        }
        assertFalse(QuicCore.usesSidecar(vless))
        vless.coreEngine = "singbox"
        assertTrue(QuicCore.usesSingBox(vless))
        assertEquals(QuicCore.Engine.SING_BOX, QuicCore.engineOf(vless))
        val root = JsonParser.parseString(QuicCore.of(vless).configText(null)).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("vless", outbound.get("type").asString)
        assertEquals("ws", outbound.getAsJsonObject("transport").get("type").asString)
        assertTrue(outbound.getAsJsonObject("tls").get("enabled").asBoolean)
    }

    @Test
    fun xhttpRealityAutoSingBox() {
        val vless = profile(EConfigType.VLESS).apply {
            password = "8f7a1c2e-0b3d-4e5f-9a6b-1c2d3e4f5a6b"
            network = "xhttp"
            security = "reality"
            publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            shortId = "abcd"
            xhttpMode = "packet-up"
            path = "/x"
        }
        assertTrue(QuicCore.usesSingBox(vless))
        val root = JsonParser.parseString(QuicCore.of(vless).configText(null)).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("xhttp", outbound.getAsJsonObject("transport").get("type").asString)
        assertTrue(
            outbound.getAsJsonObject("tls").getAsJsonObject("reality")
                .get("enabled").asBoolean
        )
    }

    @Test
    fun byedpiArgsAreValidated() {
        val args = QuicCore.parseByedpiArgs(
            "--disorder 1 --auto=torst --tlsrec 1+s --daemon --ip 0.0.0.0 --port 9999 --evil x"
        )
        assertEquals(listOf("--disorder", "1", "--auto=torst", "--tlsrec", "1+s"), args)
        val profile = profile(EConfigType.BYEDPI).apply {
            engineParameters = "--fake -1 --ttl 8"
        }
        assertNull(QuicCore.normalize(profile))
        assertEquals(QuicCore.Engine.BYEDPI, QuicCore.engineOf(profile))
    }

    @Test
    fun gephAndLanternNeedNoServer() {
        val geph = profile(EConfigType.GEPH)
        assertNull(QuicCore.normalize(geph))
        val yaml = QuicCore.of(geph).configText(null)
        assertTrue(yaml.contains("legacy_username_password"))
        assertTrue(yaml.contains("broker_keys"))
        val lantern = profile(EConfigType.LANTERN)
        assertNull(QuicCore.normalize(lantern))
        assertEquals(QuicCore.Engine.LANTERN, QuicCore.engineOf(lantern))
        assertNull(QuicCore.normalize(profile(EConfigType.GEPH).apply {
            username = ""; password = ""
        }).let { if (it == QuicCore.Problem.CREDENTIALS_MISSING) null else it })
    }

    @Test
    fun openVpnProfileToEndpoint() {
        val ovpn = """
            client
            dev tun
            proto udp
            remote vpn.example.com 1194
            remote 1.2.3.4 443 tcp
            cipher AES-256-GCM
            auth SHA512
            auth-user-pass
            <ca>
            -----BEGIN CERTIFICATE-----
            MIIB
            -----END CERTIFICATE-----
            </ca>
            <tls-auth>
            -----BEGIN OpenVPN Static key V1-----
            abc
            -----END OpenVPN Static key V1-----
            </tls-auth>
            key-direction 1
        """.trimIndent()
        assertTrue(OpenVpnFmt.looksLikeOpenVpn(ovpn))
        val parsed = OpenVpnFmt.parse(ovpn, "test")
        assertNotNull(parsed)
        parsed!!.username = "vpn"
        parsed.password = "vpn"
        assertNull(QuicCore.normalize(parsed))
        val root = JsonParser.parseString(QuicCore.of(parsed).configText(null)).asJsonObject
        val endpoint = root.getAsJsonArray("endpoints")[0].asJsonObject
        assertEquals("openvpn-client", endpoint.get("type").asString)
        assertEquals(2, endpoint.getAsJsonArray("servers").size())
        assertEquals(
            "tls_auth",
            endpoint.getAsJsonObject("tls").getAsJsonObject("control_wrap")
                .get("type").asString,
        )
    }

    @Test
    fun singBoxImportKeepsSingBoxEngine() {
        val json = """
            {"outbounds":[{"type":"vless","tag":"sb","server":"example.com",
            "server_port":443,"uuid":"8f7a1c2e-0b3d-4e5f-9a6b-1c2d3e4f5a6b",
            "transport":{"type":"xhttp","path":"/x","mode":"stream-one"},
            "tls":{"enabled":true,"server_name":"example.com",
            "reality":{"enabled":true,"public_key":"AAAA","short_id":"ab"}}}]}
        """.trimIndent()
        val profiles = SingBoxFmt.parse(json)
        assertEquals(1, profiles.size)
        assertEquals("singbox", profiles[0].coreEngine)
        assertTrue(QuicCore.usesSingBox(profiles[0]))
    }

    @Test
    fun ianaTlsCipherNamesAreTranslated() {
        // Hyphenated IANA names, as some providers publish them;
        // sing-openvpn only accepts OpenSSL or underscored IANA.
        assertEquals(
            listOf("ECDHE-ECDSA-AES256-GCM-SHA384"),
            OpenVpnFmt.translateTlsCiphers("TLS-ECDHE-ECDSA-WITH-AES-256-GCM-SHA384"),
        )
        assertEquals(
            listOf(
                "ECDHE-ECDSA-AES128-GCM-SHA256",
                "ECDHE-RSA-CHACHA20-POLY1305",
                "TLS_AES_256_GCM_SHA384",
            ),
            OpenVpnFmt.translateTlsCiphers(
                "TLS-ECDHE-ECDSA-WITH-AES-128-GCM-SHA256:" +
                    "TLS-ECDHE-RSA-WITH-CHACHA20-POLY1305-SHA256:" +
                    "TLS-AES-256-GCM-SHA384",
            ),
        )
        // Unknown / unsupported tokens drop out instead of killing the
        // whole endpoint; already-supported names pass through.
        assertEquals(
            listOf("ECDHE-RSA-AES256-GCM-SHA384"),
            OpenVpnFmt.translateTlsCiphers(
                "TLS-RSA-WITH-RC4-128-SHA:ECDHE-RSA-AES256-GCM-SHA384:BOGUS-CIPHER",
            ),
        )
        assertTrue(OpenVpnFmt.translateTlsCiphers("TLS-RSA-WITH-NULL-SHA").isEmpty())
        assertTrue(OpenVpnFmt.translateTlsCiphers(null).isEmpty())
    }

    @Test
    fun importedProfileEndpointCarriesTranslatedCipher() {
        val ovpn = """
            client
            dev tun
            remote 1.2.3.4 80 tcp
            remote 1.2.3.4 53 udp
            cipher AES-256-GCM
            auth SHA512
            tls-cipher TLS-ECDHE-ECDSA-WITH-AES-256-GCM-SHA384:TLS-ECDHE-RSA-WITH-AES-128-GCM-SHA256
            tls-ciphersuites TLS-AES-256-GCM-SHA384:TLS-CHACHA20-POLY1305-SHA256
            tls-version-min 1.2
            verify-x509-name vpn.example name
            <ca>
            -----BEGIN CERTIFICATE-----
            MIIB
            -----END CERTIFICATE-----
            </ca>
            <cert>
            -----BEGIN CERTIFICATE-----
            MIIC
            -----END CERTIFICATE-----
            </cert>
            <key>
            -----BEGIN PRIVATE KEY-----
            MIIE
            -----END PRIVATE KEY-----
            </key>
        """.trimIndent()
        val parsed = OpenVpnFmt.parse(ovpn, "imported")
        assertNotNull(parsed)
        val root = JsonParser.parseString(QuicCore.of(parsed!!).configText(null)).asJsonObject
        // OpenVPN sessions log at debug: sing-openvpn writes the real
        // session failure (auth/TLS/cipher) below info, and at info the
        // user only ever saw the probe's closed pipe.
        assertEquals("debug", root.getAsJsonObject("log").get("level").asString)
        val tls = root.getAsJsonArray("endpoints")[0].asJsonObject.getAsJsonObject("tls")
        assertEquals(
            "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES128-GCM-SHA256:" +
                "TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256",
            tls.get("cipher").asString,
        )
        // Nothing supported left: no tls.cipher is written at all.
        val unsupported = OpenVpnFmt.parse(
            ovpn.replace(
                Regex("tls-cipher .*"), "tls-cipher TLS-RSA-WITH-RC4-128-SHA",
            ).replace(Regex("tls-ciphersuites .*\n"), ""),
            "imported",
        )
        val unsupportedTls = JsonParser.parseString(
            QuicCore.of(unsupported!!).configText(null),
        ).asJsonObject.getAsJsonArray("endpoints")[0].asJsonObject
            .getAsJsonObject("tls")
        assertFalse(unsupportedTls.has("cipher"))
    }

    @Test
    fun gephSecretNormalization() {
        assertEquals(
            "1234567890123456",
            QuicCore.normalizeGephSecret("1234 5678-9012 3456"),
        )
        // Persian and Arabic-Indic digits fold to ASCII.
        assertEquals(
            "1234567890123456",
            QuicCore.normalizeGephSecret("۱۲۳۴۵۶۷۸۹۰۱۲۳۴۵۶"),
        )
        assertEquals(
            "1234567890123456",
            QuicCore.normalizeGephSecret("١٢٣٤٥٦٧٨٩٠١٢٣٤٥٦"),
        )
        assertNull(QuicCore.normalizeGephSecret("1234567890"))
        assertNull(QuicCore.normalizeGephSecret("1".repeat(41)))
        assertNull(QuicCore.normalizeGephSecret("1234abcd567890123456"))
        assertNull(QuicCore.normalizeGephSecret(""))
        assertNull(QuicCore.normalizeGephSecret(null))
        // Defensive normalisation in the generated config itself.
        val geph = profile(EConfigType.GEPH).apply {
            username = ""; password = ""
            engineParameters = """{"exit":"auto","secret":"۱۲۳۴ 5678-9012 3456"}"""
        }
        assertNull(QuicCore.normalize(geph))
        val yaml = QuicCore.of(geph).configText(null)
        assertTrue(yaml.contains("secret: \"1234567890123456\""))
        assertTrue(yaml.contains("geph-cache-"))
        assertFalse(yaml.contains("legacy_username_password"))
    }

    @Test
    fun openVpnCipherIsAlwaysDataCiphersFallback() {
        // A SoftEther-style shape: cipher + data-ciphers, auth SHA1,
        // and a server that may neither push nor announce a cipher.
        // cipher must ride as data_ciphers_fallback even when
        // data-ciphers exists, or negotiation dies.
        val ovpn = """
            client
            dev tun
            proto tcp
            remote 1.2.3.4 443
            cipher AES-128-CBC
            data-ciphers AES-128-CBC
            auth SHA1
            keepalive 10 30
            comp-lzo
            mssfix 0
            <ca>
            -----BEGIN CERTIFICATE-----
            MIIB
            -----END CERTIFICATE-----
            </ca>
        """.trimIndent()
        val parsed = OpenVpnFmt.parse(ovpn, "imported")!!
        val endpoint = JsonParser.parseString(
            QuicCore.of(parsed).configText(null),
        ).asJsonObject.getAsJsonArray("endpoints")[0].asJsonObject
        assertEquals("AES-128-CBC", endpoint.get("data_ciphers_fallback").asString)
        assertEquals("10s", endpoint.get("ping_interval").asString)
        assertEquals("30s", endpoint.get("ping_restart").asString)
        assertEquals("adaptive", endpoint.get("compression_lzo").asString)
        assertTrue(endpoint.get("mss_fix_disabled").asBoolean)
        assertTrue(endpoint.get("redirect_gateway").asBoolean)

        // An explicit data-ciphers-fallback wins over cipher.
        val explicit = OpenVpnFmt.parse(
            ovpn + "\ndata-ciphers-fallback AES-256-GCM\nroute-nopull\n",
            "imported",
        )!!
        val explicitEndpoint = JsonParser.parseString(
            QuicCore.of(explicit).configText(null),
        ).asJsonObject.getAsJsonArray("endpoints")[0].asJsonObject
        assertEquals(
            "AES-256-GCM",
            explicitEndpoint.get("data_ciphers_fallback").asString,
        )
        assertTrue(explicitEndpoint.get("route_no_pull").asBoolean)
        assertFalse(
            explicitEndpoint.has("redirect_gateway") &&
                explicitEndpoint.get("redirect_gateway").asBoolean,
        )
    }

}
