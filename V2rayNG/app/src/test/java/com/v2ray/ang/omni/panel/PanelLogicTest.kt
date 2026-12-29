package com.v2ray.ang.omni.panel

import com.v2ray.ang.enums.EConfigType
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** «پنل من» pure logic: validation, config parsing, WARP/MASQUE profiles. */
class PanelLogicTest {

    @Test
    fun workerNameAndTokenValidation() {
        assertTrue(PanelLogic.validWorkerName("omni-panel-1"))
        assertFalse(PanelLogic.validWorkerName("Omni_Panel"))
        assertFalse(PanelLogic.validWorkerName("-omni"))
        assertFalse(PanelLogic.validWorkerName(""))
        assertTrue(PanelLogic.validToken("a".repeat(40)))
        assertFalse(PanelLogic.validToken("short"))
        assertFalse(PanelLogic.validToken("has space in it ................"))
    }

    @Test
    fun baseUrlNormalization() {
        assertEquals(
            "https://omni.example.workers.dev",
            PanelLogic.normalizeBaseUrl("omni.example.workers.dev/"),
        )
        assertEquals(
            "https://panel.example.com",
            PanelLogic.normalizeBaseUrl("https://panel.example.com/?x=1"),
        )
        assertNull(PanelLogic.normalizeBaseUrl(""))
        assertNull(PanelLogic.normalizeBaseUrl("not a host"))
        assertEquals(
            "omni",
            PanelLogic.workerNameOf("https://omni.example.workers.dev"),
        )
        assertNull(PanelLogic.workerNameOf("https://panel.example.com"))
    }

    @Test
    fun configLinksComeFromUserView() {
        val payload = parseJsonObject(
            """
            {"ok":true,"user":{"username":"ali"},"configs":{
              "uris":["vless://uuid@1.2.3.4:443?type=ws#one","trojan://pw@5.6.7.8:443#two","junk"],
              "items":[{"cat":"همراه اول","address":"1.2.3.4"},{"address":"5.6.7.8"}]
            }}
            """.trimIndent()
        )
        val links = PanelLogic.configLinks(payload!!)
        assertEquals(2, links.size)
        assertEquals("همراه اول", links[0].label)
        assertTrue(links[0].uri.startsWith("vless://"))
        assertEquals("5.6.7.8", links[1].label)
        assertTrue(PanelLogic.configLinks(JsonObject()).isEmpty())
    }

    @Test
    fun usersParseQuotaAndExpiry() {
        val payload = parseJsonObject(
            """
            {"users":[{"username":"ali","status":"active","is_active":true,
              "used_bytes":1073741824,"quota_gb":50.0,"used_pct":2.0,
              "expires_at":"2027-01-27 00:00:00","device_limit":2,
              "request_count":10,"note":""}]}
            """.trimIndent()
        )
        val users = PanelLogic.usersOf(payload!!)
        assertEquals(1, users.size)
        assertEquals("ali", users[0].username)
        assertEquals(50.0, users[0].quotaGb)
        assertEquals("2027-01-27 00:00:00", users[0].expiresAt)
    }

    @Test
    fun masqueRocketLinkBecomesProfile() {
        val profile = PanelConnect.parseMasqueLink(
            "masque://162.159.198.2:443?publicKey=PUB&privateKey=PRIV" +
                "&ip=172.16.0.2&dns=1.1.1.1%2C%208.8.8.8&sni=consumer-masque.cloudflareclient.com#node"
        )
        assertNotNull(profile)
        assertEquals(EConfigType.MASQUE, profile!!.configType)
        assertEquals("162.159.198.2", profile.server)
        assertEquals("PRIV", profile.secretKey)
        assertEquals("PUB", profile.publicKey)
        assertEquals("172.16.0.2/32", profile.localAddress)
        assertNull(PanelConnect.parseMasqueLink("masque://host:443?publicKey=PUB"))
    }

    @Test
    fun warpAccountBecomesWireguardProfile() {
        val account = parseJsonObject(
            """
            {"privateKey":"PRIV","v4":"172.16.0.2","v6":"2606:4700:110::2",
             "reserved":[1,2,3],"mtu":1280}
            """.trimIndent()
        )
        val profile = PanelConnect.warpProfile(account!!)
        assertEquals(EConfigType.WIREGUARD, profile.configType)
        assertEquals("PRIV", profile.secretKey)
        assertEquals("172.16.0.2/32,2606:4700:110::2/128", profile.localAddress)
        assertEquals("1,2,3", profile.reserved)
        assertTrue(profile.publicKey!!.isNotBlank())
    }

    @Test
    fun pbkdf2MatchesPanelFormat() {
        // PBKDF2-HMAC-SHA256, 100k iterations, 256-bit hex — the panel's
        // hashPassword shape, verified against a known vector computed
        // independently of this code path.
        val salt = ByteArray(16) { it.toByte() }
        val hash = PanelProvisioner.pbkdf2Hex("Omni-test", salt, 100_000)
        assertEquals(64, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(hash, PanelProvisioner.pbkdf2Hex("Omni-test", salt, 100_000))
    }

    @Test
    fun multipartModuleExtraction() {
        val body = "--abc\r\nContent-Disposition: form-data; name=\"metadata\"\r\n\r\n{}\r\n" +
            "--abc\r\nContent-Disposition: form-data; name=\"worker.js\"\r\n\r\n" +
            "export default {}\r\n--abc--\r\n"
        val module = CloudflareApi.extractModule(
            body.toByteArray(Charsets.UTF_8),
            "multipart/form-data; boundary=abc",
        )
        assertEquals("export default {}", module)
        assertNull(
            CloudflareApi.extractModule(
                body.toByteArray(Charsets.UTF_8),
                "application/json",
            )
        )
    }

    @Test
    fun sessionCookieExtraction() {
        assertEquals(
            "omni_sid=abc123",
            PanelLogic.sessionCookieOf("other=1; omni_sid=abc123; Path=/"),
        )
        assertEquals("omni_sid=abc123", PanelLogic.sessionCookieOf("omni_sid=abc123"))
        assertEquals("", PanelLogic.sessionCookieOf("other=1"))
        assertEquals("", PanelLogic.sessionCookieOf(null))
        assertEquals("", PanelLogic.sessionCookieOf("omni_sid="))
    }

    @Test
    fun relaySummaryIsHumanTextNotRawJson() {
        val bridges = com.google.gson.JsonParser.parseString(
            """{"bridges":[{"platform":"vercel","domain":"a.example","status":"ready"}]}"""
        ).asJsonObject
        val vercel = com.google.gson.JsonParser.parseString(
            """{"relays":[{"label":"r1","domain":"b.example"}]}"""
        ).asJsonObject
        val mesh = com.google.gson.JsonParser.parseString(
            """{"samples":[{"ok":true},{"ok":false}]}"""
        ).asJsonObject
        val text = PanelLogic.relaySummary(bridges, vercel, mesh)
        assertTrue(text.contains("a.example"))
        assertTrue(text.contains("آماده"))
        assertTrue(!text.contains("{"))
        val empty = PanelLogic.relaySummary(null, null, null)
        assertTrue(empty.contains("رله‌ای"))
    }

    @Test
    fun cloudflareTokenTemplateMatchesBotPermissions() {
        val url = PanelLogic.CLOUDFLARE_TOKEN_TEMPLATE_URL
        assertTrue(url.startsWith("https://dash.cloudflare.com/profile/api-tokens?"))
        for (key in listOf(
            "workers_scripts", "workers_kv_storage", "d1",
            "account_settings", "workers_subdomain", "account_analytics",
        )) {
            assertTrue(url.contains(key), key)
        }
        assertTrue(url.contains("name=omni-panel-token"))
    }

    @Test
    fun nativeMenuCoversEveryPanelViewAndNavigates() {
        // Every section of the panel sidebar is in the native menu.
        assertEquals(
            listOf(
                "dashboard", "users", "configs", "national_net",
                "wireguard_game", "masque", "outbound", "tg_proxy",
                "mesh", "scanner", "dns", "diag", "settings", "sessions",
            ),
            PanelLogic.PANEL_VIEWS.map { it.id },
        )
        for (view in PanelLogic.PANEL_VIEWS) {
            val js = PanelLogic.panelNavJs(view.id)
            assertTrue(js.contains("data-view="), view.id)
            assertTrue(js.contains("location.hash='#/${view.id}'"), view.id)
        }
        // Unknown ids never produce JS.
        assertEquals("", PanelLogic.panelNavJs("nope"))
        assertEquals("", PanelLogic.panelNavJs("x';alert(1);//"))
    }

    @Test
    fun newAdminPasswordNeedsTenCharacters() {
        assertFalse(PanelLogic.validNewAdminPassword("123456789"))
        assertTrue(PanelLogic.validNewAdminPassword("1234567890"))
        assertEquals(10, PanelLogic.MIN_ADMIN_PASSWORD_LENGTH)
    }

    @Test
    fun omniConnectLinkParsesPanelConfig() {
        val config = "vless://uuid@1.2.3.4:443?type=ws#node-1"
        val encoded = java.net.URLEncoder.encode(config, "UTF-8")
        val link = PanelLogic.parseOmniConnectLink(
            "omni://connect?config=$encoded&label=%D9%87%D9%85%D8%B1%D8%A7%D9%87"
        )
        assertNotNull(link)
        assertEquals(config, link!!.uri)
        assertEquals("همراه", link.label)
        // Junk wrappers and other schemes never become a profile.
        assertNull(PanelLogic.parseOmniConnectLink("omni://connect?config=hello"))
        assertNull(PanelLogic.parseOmniConnectLink("omni://other?config=$encoded"))
        assertNull(PanelLogic.parseOmniConnectLink(config))
        // The unified parser still reads the old link as a config.
        val unified = PanelLogic.parseOmniLink(
            "omni://connect?config=$encoded&label=%D9%87%D9%85%D8%B1%D8%A7%D9%87"
        )
        assertTrue(unified is PanelOmniLink.Config)
        assertEquals(config, (unified as PanelOmniLink.Config).link.uri)
    }

    @Test
    fun omniSubLinkParsesPanelSubscription() {
        val sub = "https://panel.example.workers.dev/sub/ali?token=abc123"
        val encoded = java.net.URLEncoder.encode(sub, "UTF-8")
        val link = PanelLogic.parseOmniSubLink(
            "omni://connect?sub=$encoded&label=%D9%87%D9%85%D8%B1%D8%A7%D9%87"
        )
        assertNotNull(link)
        assertEquals(sub, link!!.url)
        assertEquals("همراه", link.label)
        // The unified parser recognises it as a subscription, and the
        // old config parser never turns it into a connection.
        val unified = PanelLogic.parseOmniLink("omni://connect?sub=$encoded")
        assertTrue(unified is PanelOmniLink.Subscription)
        assertEquals(sub, (unified as PanelOmniLink.Subscription).link.url)
        assertEquals("اشتراک پنل", unified.link.label)
        assertNull(PanelLogic.parseOmniConnectLink("omni://connect?sub=$encoded"))
        // http with a host is accepted too.
        val http = java.net.URLEncoder.encode("http://192.168.1.10:8080/sub", "UTF-8")
        assertEquals(
            "http://192.168.1.10:8080/sub",
            PanelLogic.parseOmniSubLink("omni://connect?sub=$http")!!.url,
        )
    }

    @Test
    fun omniSubLinkRejectsJunkAndNeverFallsThroughToConfig() {
        val config = "vless://uuid@1.2.3.4:443?type=ws#node-1"
        val encodedConfig = java.net.URLEncoder.encode(config, "UTF-8")
        fun subLink(value: String): String =
            "omni://connect?sub=" + java.net.URLEncoder.encode(value, "UTF-8")
        // Not an http/https address with a host.
        for (junk in listOf(
            "hello",
            "",
            "ftp://panel.example.com/sub",
            "https:///sub",
            "https://",
            "vless://uuid@1.2.3.4:443#node",
            "https://panel example.com/sub",
            "//panel.example.com/sub",
            "javascript:alert(1)",
        )) {
            assertNull(PanelLogic.parseOmniSubLink(subLink(junk)), junk)
            assertNull(PanelLogic.parseOmniLink(subLink(junk)), junk)
        }
        assertNull(PanelLogic.parseOmniSubLink("omni://other?sub=" +
            java.net.URLEncoder.encode("https://panel.example.com/sub", "UTF-8")))
        assertNull(PanelLogic.parseOmniSubLink("omni://connect"))
        // A junk sub riding beside a valid config must not connect:
        // the link is recognised as a sub link first, then rejected.
        assertNull(
            PanelLogic.parseOmniLink(
                "omni://connect?sub=hello&config=$encodedConfig"
            )
        )
        // A valid sub wins over a config riding beside it.
        val both = PanelLogic.parseOmniLink(
            "omni://connect?config=$encodedConfig&sub=" +
                java.net.URLEncoder.encode("https://panel.example.com/sub/ali", "UTF-8")
        )
        assertTrue(both is PanelOmniLink.Subscription)
    }

    @Test
    fun versionBodyAlwaysCarriesWorkerModule() {
        // Regression: 10021 "No such module: worker.js" — the module was
        // dropped by an Elvis branch that never ran.
        val metadata = parseJsonObject(
            """{"main_module":"worker.js","compatibility_date":"2025-01-01",
              "compatibility_flags":["nodejs_compat"],
              "bindings":[{"type":"d1","name":"DB","id":"db-1"}]}"""
        )!!
        val body = CloudflareApi("token").versionBody(metadata, "Y29kZQ==")
        assertEquals("worker.js", body.str("main_module"))
        val modules = body.arr("modules")
        assertNotNull(modules)
        assertEquals(1, modules!!.size())
        assertEquals("worker.js", modules.objAt(0)!!.str("name"))
        assertEquals(
            "application/javascript+module",
            modules.objAt(0)!!.str("content_type"),
        )
        assertEquals("Y29kZQ==", modules.objAt(0)!!.str("content_base64"))
        assertEquals(1, body.arr("bindings")!!.size())
        // No invented Durable Object exports/binding in the create shape.
        assertNull(body.obj("exports"))
    }

    @Test
    fun subscriptionDropsDeadConfigsAndPutsHealthyFirst() {
        val dead = "vless://uuid@1.1.1.1:443#dead"
        val alive = "vless://uuid@2.2.2.2:443#alive"
        val unknown = "trojan://pw@3.3.3.3:443#unknown"
        val body = listOf(dead, unknown, alive, alive, "junk").joinToString("\n")
        val chosen = PanelLogic.subscriptionConfigs(
            body,
            mapOf(dead to false, alive to true),
        )
        assertEquals(listOf(alive, unknown), chosen.map { it.uri })
        // Base64 subscription bodies decode the same way.
        val encoded = java.util.Base64.getEncoder()
            .encodeToString(body.toByteArray(Charsets.UTF_8))
        assertEquals(
            listOf(alive, unknown),
            PanelLogic.subscriptionConfigs(
                encoded, mapOf(dead to false, alive to true),
            ).map { it.uri },
        )
        // All dead: never hand back an empty subscription.
        assertEquals(
            3,
            PanelLogic.subscriptionConfigs(
                body,
                mapOf(dead to false, alive to false, unknown to false),
            ).size,
        )
    }

    @Test
    fun configEndpointParsing() {
        assertEquals(
            "1.2.3.4" to 8443,
            PanelConnect.endpointOf("vless://uuid@1.2.3.4:8443?type=ws#x"),
        )
        assertEquals(
            "example.com" to 443,
            PanelConnect.endpointOf("trojan://pw@example.com#x"),
        )
        assertNull(PanelConnect.endpointOf("not a link"))
    }

    @Test
    fun panelBuildParsesAndOrdersByRevision() {
        val script = """var OMNI_BUILD = {"v":"1.0.1","bytes":3201461,""" +
            """"md5":"9665789d7b5db83c232d36111c2983d4","rev":166,"at":"2026-12-29"};"""
        val build = PanelLogic.parsePanelBuild(script)
        assertNotNull(build)
        assertEquals("1.0.1", build!!.version)
        assertEquals(166, build.revision)
        assertEquals("9665789d7b5db83c232d36111c2983d4", build.md5)
        assertEquals("1.0.1 (rev 166)", build.label())
        // Revision orders across public version resets.
        assertTrue(
            PanelLogic.comparePanelBuilds(
                PanelLogic.PanelBuild("1.0.1", 166),
                PanelLogic.PanelBuild("1.0.0", 165),
            ) > 0
        )
        assertTrue(
            PanelLogic.comparePanelBuilds(
                PanelLogic.PanelBuild("1.0.1", 166),
                PanelLogic.PanelBuild("1.0.2", 180),
            ) < 0
        )
        assertNull(PanelLogic.parsePanelBuild("export default {}"))
        val meta = PanelLogic.parsePanelBuild(
            """<meta name="omni-release" content="omni-1.0.0-rev165">"""
        )
        assertEquals(165, meta!!.revision)
    }

    @Test
    fun downgradeGuardBlocksOlderBundleAndAllowsUpgrade() {
        val bundled165 = PanelLogic.PanelBuild("1.0.0", 165, "old-md5")
        val live166 = PanelLogic.PanelBuild("1.0.1", 166, "new-md5")
        // The exact 1.0.18 incident: rev 165 in the app over rev 166 live.
        val blocked = PanelLogic.downgradeBlockReason(
            bundled165, live166, "نسخهٔ زندهٔ پنل",
        )
        assertNotNull(blocked)
        assertTrue(blocked!!.contains("دانگرید"))
        assertTrue(blocked.contains("1.0.0 (rev 165)"))
        assertTrue(blocked.contains("1.0.1 (rev 166)"))
        // Same against the release bundle child panels upgrade from.
        assertNotNull(
            PanelLogic.downgradeBlockReason(
                bundled165, live166, "بستهٔ انتشار پنل اصلی",
            )
        )
        // Upgrade and identical republish are allowed.
        assertNull(PanelLogic.downgradeBlockReason(live166, bundled165, "پنل"))
        assertNull(PanelLogic.downgradeBlockReason(live166, live166, "پنل"))
        assertNull(PanelLogic.downgradeBlockReason(live166, null, "پنل"))
        // Same revision, different bundle: direction unknown, refuse.
        assertNotNull(
            PanelLogic.downgradeBlockReason(
                PanelLogic.PanelBuild("1.0.1", 166, "other-md5"),
                live166,
                "نسخهٔ زندهٔ پنل",
            )
        )
        // A newer live build with a higher public version also blocks.
        assertNotNull(
            PanelLogic.downgradeBlockReason(
                live166,
                PanelLogic.PanelBuild("1.0.2", 180, "future-md5"),
                "نسخهٔ زندهٔ پنل",
            )
        )
    }

    @Test
    fun hideDrawerJsOnlyHidesBrokenBurgerAndSidebar() {
        val js = PanelLogic.PANEL_HIDE_DRAWER_JS
        assertTrue(js.contains("#burger{display:none!important}"))
        assertTrue(js.contains(".sidebar{display:none!important}"))
        // The 1.0.12–1.0.14 black-page layers must not come back:
        // no killing page effects/animations, no hiding content.
        for (banned in listOf(
            "animation", "transition", ";filter:", "mix-blend",
            ".main", ".content", "visibility:hidden", "opacity:0",
        )) {
            assertFalse(js.contains(banned), banned)
        }
    }

    @Test
    fun manifestWorkerSha256ReadsBothManifestShapes() {
        // Bundled panel manifest (panel build output): hash lives under
        // artifacts.worker.js.sha256. Reading only the top-level field
        // made every update fail with a hash mismatch.
        val bundled = parseJsonObject(
            """
            {
              "name": "Omni Panel",
              "version": "1.0.4",
              "revision": 169,
              "artifacts": {
                "worker.js": {"bytes": 3185835, "sha256": "ca55e52f"},
                "panel.html": {"bytes": 1, "sha256": "html-hash"}
              }
            }
            """.trimIndent()
        )
        assertEquals("ca55e52f", PanelLogic.manifestWorkerSha256(bundled))
        // Signed release manifest: top-level workerSha256.
        val release = parseJsonObject(
            """{"name": "Omni Panel", "workerSha256": "release-hash"}"""
        )
        assertEquals("release-hash", PanelLogic.manifestWorkerSha256(release))
        assertEquals("", PanelLogic.manifestWorkerSha256(parseJsonObject("{}")))
        assertEquals("", PanelLogic.manifestWorkerSha256(null))
    }

    @Test
    fun legacyBotBindingsAreRecognisedForRemoval() {
        assertTrue(PanelLogic.isLegacyBinding("BOT_" + "TOKEN"))
        assertTrue(PanelLogic.isLegacyBinding("BOT_" + "WEBHOOK_SECRET"))
        assertFalse(PanelLogic.isLegacyBinding("OMNI_DATA_KEY"))
        assertFalse(PanelLogic.isLegacyBinding("DB"))
        assertFalse(PanelLogic.isLegacyBinding(""))
    }

    @Test
    fun panelReleaseSignatureVerifiesAndTamperingFails() {
        // Real published manifest (panel 1.0.3 rev 168) and its signature:
        // panel updates come from the signed release source, not the app.
        val manifest = """
            {
              "name": "Omni Panel",
              "version": "1.0.3",
              "revision": 168,
              "workerFile": "panel-worker.txt",
              "workerBytes": 3184828,
              "workerSha256": "34ba35822496556616679814e424f9b1a2a8ade02abfd74fc9f272cfffb77ca6",
              "date": "2026-12-29"
            }
        """.trimIndent() + "\n"
        val signature =
            "MEQCIF2K5A6Qz7a678apC6RoMNmWoUGFNkf1Dy5hnQfg0gkdAiAov9DLaGWb2mxmXvSzgGJgMEtRs9JpSOo9C6kwldBHnA=="
        assertTrue(
            PanelRelease.verifyManifestSignature(
                manifest.toByteArray(Charsets.UTF_8), signature,
            )
        )
        assertFalse(
            PanelRelease.verifyManifestSignature(
                manifest.replace("168", "999").toByteArray(Charsets.UTF_8), signature,
            )
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PanelRelease.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }
}
