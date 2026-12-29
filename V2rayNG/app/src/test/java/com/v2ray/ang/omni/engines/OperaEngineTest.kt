package com.v2ray.ang.omni.engines

import com.google.gson.JsonParser
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64

class OperaEngineTest {

    @Test
    fun requestedGeoUsesExactReferenceForm() {
        assertEquals("\"EU\",,", OperaEngine.requestedGeo("EU"))
        assertEquals("\"AS\",,", OperaEngine.requestedGeo("as"))
    }

    @Test
    fun authRefusalOnlyForAuthenticationCodes() {
        assertTrue(OperaEngine.OperaApiException(401, 0, "x").isAuthRefusal)
        assertTrue(OperaEngine.OperaApiException(403, 0, "x").isAuthRefusal)
        assertTrue(OperaEngine.OperaApiException(200, 401, "x").isAuthRefusal)
        assertTrue(OperaEngine.OperaApiException(200, 403, "x").isAuthRefusal)
        // Other return_codes must not nuke a working device identity.
        assertFalse(OperaEngine.OperaApiException(200, 5, "geo unavailable").isAuthRefusal)
        assertFalse(OperaEngine.OperaApiException(200, -1, "no json").isAuthRefusal)
        assertFalse(OperaEngine.OperaApiException(429, 429, "rate").isAuthRefusal)
        assertFalse(OperaEngine.OperaApiException(500, 0, "server").isAuthRefusal)
    }

    @Test
    fun digestMd5MatchesRfc2617Vector() {
        val digest = OperaEngine.digestResponse(
            algorithm = "MD5",
            username = "Mufasa",
            realm = "testrealm@host.com",
            password = "Circle Of Life",
            method = "GET",
            uri = "/dir/index.html",
            nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            nc = "00000001",
            cnonce = "0a4f113b",
            qop = "auth",
        )
        assertEquals("6629fae49393a05397450978507c4ef1", digest)
    }

    @Test
    fun digestSha256MatchesRfc7616Vector() {
        val digest = OperaEngine.digestResponse(
            algorithm = "SHA-256",
            username = "Mufasa",
            realm = "http-auth@example.org",
            password = "Circle of Life",
            method = "GET",
            uri = "/dir/index.html",
            nonce = "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v",
            nc = "00000001",
            cnonce = "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ",
            qop = "auth",
        )
        assertEquals(
            "753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1",
            digest,
        )
    }

    @Test
    fun digestSessVariantsAndRejections() {
        val shaSess = OperaEngine.digestResponse(
            algorithm = "SHA-256-SESS",
            username = "Mufasa",
            realm = "http-auth@example.org",
            password = "Circle of Life",
            method = "GET",
            uri = "/dir/index.html",
            nonce = "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v",
            nc = "00000001",
            cnonce = "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ",
            qop = "auth",
        )
        assertEquals(
            "2fd51b3a77ad75bad6afad6003e818d767133c46d9e2749e7f5232ae1ea3efd7",
            shaSess,
        )
        val md5Sess = OperaEngine.digestResponse(
            algorithm = "MD5-sess",
            username = "Mufasa",
            realm = "testrealm@host.com",
            password = "Circle Of Life",
            method = "GET",
            uri = "/dir/index.html",
            nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            nc = "00000001",
            cnonce = "0a4f113b",
            qop = "auth",
        )
        assertEquals("8e3825c57e897f5a0dec6c2d4e5059d0", md5Sess)
        // Only qop=auth; unknown algorithms are refused, not approximated.
        assertNull(
            OperaEngine.digestResponse(
                "SHA-256", "u", "r", "p", "GET", "/", "n", "00000001", "c", "auth-int",
            ),
        )
        assertNull(
            OperaEngine.digestResponse(
                "SHA-512-256", "u", "r", "p", "GET", "/", "n", "00000001", "c", "auth",
            ),
        )
    }

    @Test
    fun digestChallengeParsingKeepsQuotedCommasAndHyphens() {
        val params = OperaEngine.parseDigestChallenge(
            "Digest realm=\"se\", nonce=\"abc123\", qop=\"auth,auth-int\", " +
                "algorithm=SHA-256-SESS, stale=true",
        )
        assertEquals("se", params["realm"])
        assertEquals("abc123", params["nonce"])
        assertEquals("auth,auth-int", params["qop"])
        assertEquals("SHA-256-SESS", params["algorithm"])
        assertEquals("true", params["stale"])
        assertEquals("auth", OperaEngine.chooseQop(params["qop"]))
        assertEquals("auth", OperaEngine.chooseQop("auth-int, auth"))
        assertNull(OperaEngine.chooseQop("auth-int"))
        assertNull(OperaEngine.chooseQop(null))
    }

    @Test
    fun cookieJarReplacesByName() {
        val jar = OperaEngine.OperaCookieJar()
        val url = "https://203.0.113.9/v4/discover".toHttpUrl()
        fun cookie(value: String) = Cookie.Builder()
            .name("session").value(value).domain("203.0.113.9").path("/").build()
        jar.saveFromResponse(url, listOf(cookie("old")))
        // A later login on a different API IP replaces, never queues behind.
        jar.saveFromResponse(
            "https://198.51.100.4/v4/subscriber_login".toHttpUrl(),
            listOf(cookie("new")),
        )
        val loaded = jar.loadForRequest(url)
        assertEquals(1, loaded.size)
        assertEquals("new", loaded.single().value)
    }

    @Test
    fun emailLocalPartIsBase64Of32RandomBytes() {
        val first = OperaEngine.randomEmailLocal()
        val second = OperaEngine.randomEmailLocal()
        assertEquals(32, Base64.getUrlDecoder().decode(first).size)
        assertTrue(first.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertNotEquals(first, second)
    }

    @Test
    fun geosPreferCountryCodeOverCountryName() {
        val json = JsonParser.parseString(
            """{"data":{"geos":[
                 {"country":"Germany","country_code":"DE","name":"Germany"},
                 {"country":"Netherlands","country_code":"NL","name":"Netherlands"}
               ]}}""",
        ).asJsonObject
        val geos = OperaEngine.parseGeos(json)
        assertEquals(listOf("DE", "NL"), geos.map { it.code })
    }

    @Test
    fun discoverHostMustSitUnderSecTunnel() {
        val json = JsonParser.parseString(
            """{"data":{"ips":[
                 {"ip":"203.0.113.1","host":"eu1.sec-tunnel.com","ports":[443],
                  "geo":{"country_code":"DE"}},
                 {"ip":"203.0.113.2","host":"evil.example.com","ports":[443],
                  "geo":{"country_code":"NL"}},
                 {"ip":"203.0.113.3","host":"sec-tunnel.com","ports":[8443],
                  "geo":{"country_code":"FR"}},
                 {"ip":"203.0.113.4","ports":[443],"geo":{}}
               ]}}""",
        ).asJsonObject
        val upstreams = OperaEngine.parseDiscover(json, "user", "pass")
        assertEquals(3, upstreams.size)
        assertEquals("eu1.sec-tunnel.com", upstreams[0].certName)
        // A foreign host is replaced by the constructed name, never trusted.
        assertEquals("nl0.sec-tunnel.com", upstreams[1].certName)
        // The bare domain is not under itself; constructed from country.
        assertEquals("fr0.sec-tunnel.com", upstreams[2].certName)
        // No-SNI is the primary form; the cert name stays pinned.
        assertTrue(upstreams.all { it.noSni })
        assertTrue(upstreams.all { it.effectiveSni.isEmpty() })
        assertEquals("203.0.113.1", upstreams[0].host)
    }

    @Test
    fun proxyHostValidation() {
        assertEquals("eu0.sec-tunnel.com", OperaEngine.validProxyHost("EU0.Sec-Tunnel.com."))
        assertNull(OperaEngine.validProxyHost("sec-tunnel.com"))
        assertNull(OperaEngine.validProxyHost("eu0.sec-tunnel.com.evil.com"))
        assertNull(OperaEngine.validProxyHost("evilsec-tunnel.com"))
        assertNull(OperaEngine.validProxyHost(""))
        assertEquals("de0.sec-tunnel.com", OperaEngine.constructedProxyHost("DE"))
        assertNull(OperaEngine.constructedProxyHost("D1"))
        assertNull(OperaEngine.constructedProxyHost(""))
    }

    @Test
    fun passwordStalenessAroundOneHour() {
        val now = 10_000_000_000L
        assertTrue(OperaEngine.isPasswordStale(0L, now))
        assertFalse(OperaEngine.isPasswordStale(now - 30L * 60L * 1000L, now))
        assertTrue(OperaEngine.isPasswordStale(now - 61L * 60L * 1000L, now))
    }

    /**
     * The API leg dials by IP literal, so the ClientHello must carry no
     * SNI extension. A raw socket that explicitly sets SNI proves the
     * capture and the parser can see one when it is there. (OkHttp's
     * Android platform is a stub in unit tests and sets no SNI at all
     * here, so the contrast cannot go through OkHttp itself.)
     */
    @Test
    fun apiClientSendsNoSniToIpLiteral() {
        val ipHello = captureClientHello("127.0.0.1")
        assertTrue(ipHello.size > 100, "captured a real ClientHello")
        assertEquals(22, ipHello[0].toInt())
        assertFalse(hasSniExtension(ipHello), "IP-literal ClientHello carried SNI")
        assertFalse(String(ipHello, Charsets.US_ASCII).contains("sec-tunnel"))
        val nameHello = captureRawSniClientHello()
        assertTrue(hasSniExtension(nameHello), "explicit-SNI ClientHello should carry SNI")
        assertTrue(String(nameHello, Charsets.US_ASCII).contains("localhost"))
    }

    private fun captureRawSniClientHello(): ByteArray {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val captured = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val read = try {
                            input.read(buffer)
                        } catch (error: Exception) {
                            break
                        }
                        if (read < 0) break
                        captured.write(buffer, 0, read)
                        val bytes = captured.toByteArray()
                        if (bytes.size >= 5) {
                            val recordLength = ((bytes[3].toInt() and 0xff) shl 8) or
                                (bytes[4].toInt() and 0xff)
                            if (bytes.size >= 5 + recordLength) break
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        runCatching {
            val factory = javax.net.ssl.SSLSocketFactory.getDefault()
                as javax.net.ssl.SSLSocketFactory
            val socket = factory.createSocket("127.0.0.1", server.localPort)
                as javax.net.ssl.SSLSocket
            val parameters = socket.sslParameters
            parameters.serverNames = listOf(javax.net.ssl.SNIHostName("localhost"))
            socket.sslParameters = parameters
            socket.soTimeout = 2_000
            runCatching { socket.startHandshake() }
            socket.close()
        }
        reader.join(3_000)
        server.close()
        return captured.toByteArray()
    }

    private fun captureClientHello(host: String): ByteArray {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val captured = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val read = try {
                            input.read(buffer)
                        } catch (error: Exception) {
                            break
                        }
                        if (read < 0) break
                        captured.write(buffer, 0, read)
                        val bytes = captured.toByteArray()
                        if (bytes.size >= 5) {
                            val recordLength = ((bytes[3].toInt() and 0xff) shl 8) or
                                (bytes[4].toInt() and 0xff)
                            if (bytes.size >= 5 + recordLength) break
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val client = OperaEngine.newApiClient()
        runCatching {
            client.newCall(
                Request.Builder().url("https://$host:${server.localPort}/v4/discover").build(),
            ).execute().close()
        }
        reader.join(3_000)
        server.close()
        return captured.toByteArray()
    }

    /** Walks a TLS ClientHello looking for the server_name extension (0). */
    private fun hasSniExtension(hello: ByteArray): Boolean {
        if (hello.size < 5 || hello[0].toInt() != 22) return false
        var offset = 5 // record header
        if (hello[offset].toInt() != 1) return false // client_hello
        offset += 4 // handshake header
        offset += 2 + 32 // version + random
        offset += 1 + (hello[offset].toInt() and 0xff) // session id
        val cipherLength = ((hello[offset].toInt() and 0xff) shl 8) or
            (hello[offset + 1].toInt() and 0xff)
        offset += 2 + cipherLength
        offset += 1 + (hello[offset].toInt() and 0xff) // compression methods
        if (offset + 2 > hello.size) return false
        val extensionsLength = ((hello[offset].toInt() and 0xff) shl 8) or
            (hello[offset + 1].toInt() and 0xff)
        offset += 2
        val end = minOf(hello.size, offset + extensionsLength)
        while (offset + 4 <= end) {
            val type = ((hello[offset].toInt() and 0xff) shl 8) or
                (hello[offset + 1].toInt() and 0xff)
            val length = ((hello[offset + 2].toInt() and 0xff) shl 8) or
                (hello[offset + 3].toInt() and 0xff)
            if (type == 0) return true
            offset += 4 + length
        }
        return false
    }

    @Test
    fun fallbackEndpointsCoverAllRegions() {
        // 801 (No Available Proxies for Region) is SurfEasy refusing
        // discover for the network's IP; the built-in endpoints are the
        // ones seen in live discover, per region, dialled by IP with the
        // sec-tunnel host as SNI/cert name.
        for (geo in listOf("EU", "AS", "AM")) {
            val upstreams = OperaEngine.fallbackUpstreams(geo, "user", "pass")
            assertTrue(upstreams.isNotEmpty(), "no fallback for $geo")
            for (upstream in upstreams) {
                assertEquals(443, upstream.port)
                assertTrue(upstream.host.matches(Regex("""\d+\.\d+\.\d+\.\d+""")))
                assertTrue(upstream.sni.endsWith(".sec-tunnel.com"))
                assertEquals(upstream.sni, upstream.certName)
                assertTrue(upstream.noSni)
            }
        }
        assertEquals(4, OperaEngine.fallbackUpstreams("EU", "u", "p").size)
        assertEquals(4, OperaEngine.fallbackUpstreams("AM", "u", "p").size)
        assertEquals(1, OperaEngine.fallbackUpstreams("AS", "u", "p").size)
        assertTrue(OperaEngine.fallbackUpstreams("XX", "u", "p").isEmpty())
    }

    @Test
    fun noProxiesForRegionIs801Only() {
        assertTrue(
            OperaEngine.isNoProxiesForRegion(
                OperaEngine.OperaApiException(200, 801, "No Available Proxies for Region"),
            ),
        )
        assertFalse(
            OperaEngine.isNoProxiesForRegion(
                OperaEngine.OperaApiException(500, 500, "boom"),
            ),
        )
        assertFalse(OperaEngine.isNoProxiesForRegion(RuntimeException("801")))
    }
}
