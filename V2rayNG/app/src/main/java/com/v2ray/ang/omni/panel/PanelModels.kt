package com.v2ray.ang.omni.panel

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * «پنل من» — the Omni panel, inside the app. Panel operations live only
 * in the app and the panel itself.
 *
 * Everything here talks to the user's own Cloudflare account (their token)
 * and to their own panel worker. Nothing touches anybody else's live panel
 * panel: creating a panel only ever creates a new worker/database on the
 * account the user connected, after their explicit confirmation in the app,
 * and no binding or deployment of an existing live panel is changed
 * by listing, health checks or direct sign-in.
 */

/** One panel the user owns, as stored (encrypted) on this phone. */
data class OwnedPanel(
    val workerName: String,
    val accountId: String,
    val baseUrl: String,
    val databaseId: String = "",
    val adminUsername: String = "admin",
    /** Kept only inside the encrypted store; never logged or shown in lists. */
    val adminPassword: String = "",
    /** Admin session cookie from direct sign-in; encrypted store only. */
    val sessionCookie: String = "",
    val createdByApp: Boolean = false,
    val lastHealth: String = "",
    val lastCheckedAt: Long = 0L,
) {
    val id: String get() = "$accountId/$workerName"

    fun toJson(): JsonObject = JsonObject()
        .put("workerName", workerName)
        .put("accountId", accountId)
        .put("baseUrl", baseUrl)
        .put("databaseId", databaseId)
        .put("adminUsername", adminUsername)
        .put("adminPassword", adminPassword)
        .put("sessionCookie", sessionCookie)
        .put("createdByApp", createdByApp)
        .put("lastHealth", lastHealth)
        .put("lastCheckedAt", lastCheckedAt)

    companion object {
        fun fromJson(item: JsonObject): OwnedPanel = OwnedPanel(
            workerName = item.str("workerName"),
            accountId = item.str("accountId"),
            baseUrl = item.str("baseUrl"),
            databaseId = item.str("databaseId"),
            adminUsername = item.str("adminUsername", "admin").ifBlank { "admin" },
            adminPassword = item.str("adminPassword"),
            sessionCookie = item.str("sessionCookie"),
            createdByApp = item.bool("createdByApp", false),
            lastHealth = item.str("lastHealth"),
            lastCheckedAt = item.long("lastCheckedAt", 0L),
        )
    }
}

/** Live health of one panel, exactly as the bot's doctor reads it. */
data class PanelHealth(
    val state: String, // healthy | setup | degraded | offline
    val workerOk: Boolean,
    val dbOk: Boolean,
    val installed: Boolean,
    val workerStatus: Int,
    val apiStatus: Int,
    val panelName: String,
    val version: String = "",
    /** Panel revision from `/api/version` (`rev`); 0 when unknown. */
    val revision: Int = 0,
    /** Panel build md5 from `/api/version`; "" when unknown. */
    val buildMd5: String = "",
    val detail: String = "",
    val checkedAt: Long = System.currentTimeMillis(),
) {
    val healthy: Boolean get() = state == "healthy"

    fun persian(): String = when (state) {
        "healthy" -> "سالم است"
        "setup" -> "بالا است ولی هنوز راه‌اندازی نشده"
        "degraded" -> "ورکر بالا است ولی دیتابیس/API جواب درست نمی‌دهد"
        else -> "پاسخ نمی‌دهد (ممکن است خطای 1101 باشد)"
    }
}

/** One panel user (quota / expiry), as `/api/users` reports it. */
data class PanelUser(
    val username: String,
    val status: String,
    val isActive: Boolean,
    val usedBytes: Long,
    val quotaGb: Double,
    val usedPct: Double,
    val expiresAt: String?,
    val deviceLimit: Int,
    val requestCount: Long,
    val note: String,
) {
    companion object {
        fun fromJson(item: JsonObject): PanelUser = PanelUser(
            username = item.str("username"),
            status = item.str("status"),
            isActive = item.bool("is_active", false),
            usedBytes = item.long("used_bytes", 0L),
            quotaGb = item.double("quota_gb", 0.0),
            usedPct = item.double("used_pct", 0.0),
            expiresAt = item.str("expires_at").takeIf { it.isNotBlank() && it != "null" },
            deviceLimit = item.int("device_limit", 0),
            requestCount = item.long("request_count", 0L),
            note = item.str("note"),
        )
    }
}

/** One generated config link of a panel user, ready for «اتصال در Omni». */
data class PanelConfigLink(val label: String, val uri: String)

/** A panel user's subscription link, ready to import into Omni (not connect). */
data class PanelSubLink(val label: String, val url: String)

/**
 * What an `omni://connect?…` link asks the app to do. A subscription link
 * only imports the subscription; a config link (old panels) connects.
 */
sealed interface PanelOmniLink {
    data class Subscription(val link: PanelSubLink) : PanelOmniLink
    data class Config(val link: PanelConfigLink) : PanelOmniLink
}

/** Pure parsing/validation helpers, unit-tested without Android or network. */
object PanelLogic {

    private val workerNamePattern = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val tokenPattern = Regex("^[A-Za-z0-9_-]{20,300}$")
    private val usernamePattern = Regex("^[a-zA-Z0-9._-]{3,40}$")

    /** New panel admin passwords are at least this long (panel enforces it too). */
    const val MIN_ADMIN_PASSWORD_LENGTH = 10

    /**
     * Only NEW passwords (panel creation, setup, change) must reach the
     * minimum. Signing in with an existing shorter password stays allowed,
     * so this is never applied on the login path.
     */
    fun validNewAdminPassword(password: String): Boolean =
        password.length >= MIN_ADMIN_PASSWORD_LENGTH

    /**
     * One panel build identity: public version + monotonic revision +
     * panel.html md5 (the `OMNI_BUILD` stamp inside every worker bundle
     * and the `/api/version` answer). Revision is the ordering key: it
     * only ever grows, across public version resets (rev 180 of 1.0.2 is
     * newer than rev 166 of 1.0.1, and both are newer than rev 165).
     */
    data class PanelBuild(
        val version: String = "",
        val revision: Int = 0,
        val md5: String = "",
    ) {
        val known: Boolean get() = revision > 0 || version.isNotBlank()
        fun label(): String = when {
            version.isNotBlank() && revision > 0 -> "$version (rev $revision)"
            version.isNotBlank() -> version
            revision > 0 -> "rev $revision"
            else -> "نامشخص"
        }
    }

    private val omniBuildPattern = Regex(
        """OMNI_BUILD\s*=\s*\{\s*"v"\s*:\s*"([^"]*)"\s*,\s*"bytes"\s*:\s*\d+\s*,\s*"md5"\s*:\s*"([^"]*)"\s*,\s*"rev"\s*:\s*(\d+)"""
    )
    private val omniReleaseMetaPattern = Regex(
        """omni-release["']?\s+content=["']omni-([0-9][^"']*?)-rev(\d+)["']"""
    )

    /** Build stamp out of a worker bundle; null when it carries none. */
    fun parsePanelBuild(script: String): PanelBuild? {
        omniBuildPattern.find(script)?.let { match ->
            return PanelBuild(
                version = match.groupValues[1],
                revision = match.groupValues[3].toIntOrNull() ?: 0,
                md5 = match.groupValues[2],
            )
        }
        omniReleaseMetaPattern.find(script)?.let { match ->
            return PanelBuild(
                version = match.groupValues[1],
                revision = match.groupValues[2].toIntOrNull() ?: 0,
            )
        }
        return null
    }

    /** Negative when [a] is older than [b], positive when newer, 0 when equal/unknown. */
    fun comparePanelBuilds(a: PanelBuild, b: PanelBuild): Int {
        if (a.revision > 0 && b.revision > 0 && a.revision != b.revision) {
            return a.revision.compareTo(b.revision)
        }
        val byVersion = compareVersionText(a.version, b.version)
        if (byVersion != 0) return byVersion
        if (a.revision > 0 && b.revision > 0) return a.revision.compareTo(b.revision)
        return 0
    }

    private fun compareVersionText(a: String, b: String): Int {
        if (a.isBlank() || b.isBlank()) return 0
        val left = a.split('.').map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val right = b.split('.').map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(left.size, right.size)) {
            val diff = (left.getOrElse(index) { 0 }).compareTo(right.getOrElse(index) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    /**
     * Anti-downgrade guard. Root cause of the 1.0.18 incident: the app
     * bundle was rev 165 while the central panel and its
     * `releases/current` were rev 166, and «آپدیت به آخرین نسخه» happily
     * published the older bundle over both, so the connect button
     * vanished and every child panel stayed old. Publishing [candidate]
     * over [current] is refused — with a clear Persian reason — when
     * the candidate is older, or when both carry the same revision but
     * different bundle md5s (direction unknowable, never guess).
     * Returns null when publishing is safe (newer, or identical).
     */
    fun downgradeBlockReason(
        candidate: PanelBuild,
        current: PanelBuild?,
        currentLabel: String,
    ): String? {
        if (current == null || !current.known) return null
        if (!candidate.known) {
            return "نسخهٔ بسته‌ای که قرار است منتشر شود معلوم نیست؛ برای جلوگیری از " +
                "دانگرید $currentLabel (${current.label()}) عملیات متوقف شد و هیچ چیزی تغییر نکرد."
        }
        if (comparePanelBuilds(candidate, current) < 0) {
            return "نسخه‌ای که قرار است منتشر شود (${candidate.label()}) از $currentLabel " +
                "(${current.label()}) قدیمی‌تر است؛ آپدیت متوقف شد تا پنل دانگرید نشود. " +
                "هیچ چیزی تغییر نکرد."
        }
        if (candidate.revision > 0 && candidate.revision == current.revision &&
            candidate.md5.isNotBlank() && current.md5.isNotBlank() &&
            candidate.md5 != current.md5
        ) {
            return "نسخهٔ تازه و $currentLabel هر دو ${candidate.label()} هستند ولی " +
                "بسته‌هایشان یکی نیست؛ برای جلوگیری از بازنویسی نامعلوم عملیات متوقف شد " +
                "و هیچ چیزی تغییر نکرد."
        }
        return null
    }

    /**
     * Worker SHA-256 recorded in a panel manifest. The bundled panel's
     * manifest (panel build output) records it under
     * `artifacts.worker.js.sha256`; the signed release manifest records
     * it as top-level `workerSha256`. Reading only the top-level field
     * for the bundled manifest always yielded "" and made every update
     * fail with «بستهٔ پنل داخل اپ با هش ثبت‌شده نمی‌خواند» — including
     * updates that would have come from the release source. Both shapes
     * are accepted here; "" when neither records a hash.
     */
    fun manifestWorkerSha256(manifest: com.google.gson.JsonObject?): String =
        manifest.str("workerSha256").ifBlank {
            manifest.obj("artifacts")?.obj("worker.js")?.str("sha256").orEmpty()
        }

    /**
     * Bindings left over from the removed chat-bot era. They are dropped
     * on every upgrade/repair path and the secrets themselves are
     * deleted from the Worker after a successful update, so nothing of
     * that era remains on the panel.
     */
    fun isLegacyBinding(name: String): Boolean = name.startsWith("BOT_")

    fun validWorkerName(name: String): Boolean = workerNamePattern.matches(name.trim())
    fun validToken(token: String): Boolean = tokenPattern.matches(token.trim())
    fun validPanelUsername(name: String): Boolean = usernamePattern.matches(name.trim())

    /** Normalises a panel address the user typed; null when it is not one. */
    fun normalizeBaseUrl(raw: String): String? {
        var value = raw.trim().trimEnd('/')
        if (value.isBlank()) return null
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://$value"
        }
        val host = value.substringAfter("://").substringBefore('/').substringBefore(':')
        if (host.isBlank() || host.any { it.isWhitespace() } || '.' !in host) return null
        return value.substringBefore('?').trimEnd('/')
    }

    /** Worker name + account subdomain from a `*.workers.dev` panel address. */
    fun workerNameOf(baseUrl: String): String? {
        val host = baseUrl.substringAfter("://").substringBefore('/').substringBefore(':')
        val labels = host.split('.')
        return if (labels.size >= 4 && labels.takeLast(2) == listOf("workers", "dev")) {
            labels.first()
        } else {
            null
        }
    }

    /**
     * Config links out of a user view: `configs.uris` is the link list and
     * `configs.items` carries the per-address label beside it. Defensive:
     * a shape the panel does not send yields an empty list, never a guess.
     */
    fun configLinks(userJson: JsonObject): List<PanelConfigLink> {
        val configs = userJson.obj("configs")
            ?: userJson.obj("user")?.obj("configs")
            ?: return emptyList()
        val uris = configs.arr("uris") ?: return emptyList()
        val items = configs.arr("items")
        return buildList {
            for (index in 0 until uris.size()) {
                val uri = uris.strAt(index).trim()
                if (!uri.contains("://")) continue
                val item = items?.objAt(index)
                val label = item?.str("cat")?.takeIf { it.isNotBlank() }
                    ?: item?.str("address")?.takeIf { it.isNotBlank() }
                    ?: uri.substringAfterLast('#').takeIf { it.isNotBlank() }
                    ?: "کانفیگ ${index + 1}"
                add(PanelConfigLink(label = label, uri = uri))
            }
        }
    }

    fun usersOf(payload: JsonObject): List<PanelUser> {
        val array: JsonArray = payload.arr("users") ?: return emptyList()
        return buildList {
            for (index in 0 until array.size()) {
                array.objAt(index)?.let { add(PanelUser.fromJson(it)) }
            }
        }
    }

    /**
     * The bot's ready-made Cloudflare token template, byte for byte: every
     * permission the panel needs is pre-selected, so the user only taps
     * «Continue to summary» and then «Create Token» and copies the token.
     */
    const val CLOUDFLARE_TOKEN_TEMPLATE_URL =
        "https://dash.cloudflare.com/profile/api-tokens?permissionGroupKeys=" +
            "%5B%7B%22key%22%3A%22workers_scripts%22%2C%22type%22%3A%22edit%22%7D%2C" +
            "%7B%22key%22%3A%22workers_kv_storage%22%2C%22type%22%3A%22edit%22%7D%2C" +
            "%7B%22key%22%3A%22d1%22%2C%22type%22%3A%22edit%22%7D%2C" +
            "%7B%22key%22%3A%22account_settings%22%2C%22type%22%3A%22read%22%7D%2C" +
            "%7B%22key%22%3A%22workers_subdomain%22%2C%22type%22%3A%22edit%22%7D%2C" +
            "%7B%22key%22%3A%22account_analytics%22%2C%22type%22%3A%22read%22%7D%5D" +
            "&accountId=%2A&zoneId=all&name=omni-panel-token"

    /**
     * Native in-app panel menu (1.0.17) — the new way, from zero.
     *
     * The panel's own hamburger drawer inside the WebView never painted
     * above the dashboard on the phone (1.0.11, 1.0.15, 1.0.16): only
     * its top strip showed and the cards covered the rest, and every
     * CSS layer added to fix it (1.0.12–1.0.14) blacked the page out.
     * So the app no longer relies on that drawer at all: a native
     * Compose menu is drawn ABOVE the WebView (guaranteed by the
     * platform, not by page compositing), and tapping a section asks
     * the panel itself to navigate — first by clicking its own nav
     * item, else by setting its `#/view` hash, which its hashchange
     * listener turns into the same navigation. The broken in-page
     * burger/sidebar are hidden so they cannot confuse anyone; nothing
     * else in the page is touched.
     */
    data class PanelView(val id: String, val group: String, val label: String)

    val PANEL_VIEWS: List<PanelView> = listOf(
        PanelView("dashboard", "نمای کلی", "داشبورد"),
        PanelView("users", "مدیریت", "کاربران"),
        PanelView("configs", "مدیریت", "کانفیگ‌ها"),
        PanelView("national_net", "شبکه و رله", "اینترنت ملی و رله‌ها"),
        PanelView("wireguard_game", "شبکه و رله", "WARP Studio"),
        PanelView("masque", "شبکه و رله", "MASQUE Studio"),
        PanelView("outbound", "شبکه و رله", "اوت‌باند و لوکیشن"),
        PanelView("tg_proxy", "شبکه و رله", "پروکسی تلگرام"),
        PanelView("mesh", "شبکه و رله", "Causal Mesh"),
        PanelView("scanner", "ابزارها", "آزمایشگاه لبه"),
        PanelView("dns", "ابزارها", "دی‌ان‌اس"),
        PanelView("diag", "ابزارها", "عیب‌یابی"),
        PanelView("settings", "سیستم", "تنظیمات"),
        PanelView("sessions", "سیستم", "نشست‌ها"),
    )

    /** JS that navigates the panel to [viewId]; "" for an unknown id. */
    fun panelNavJs(viewId: String): String {
        if (PANEL_VIEWS.none { it.id == viewId }) return ""
        return "(function(){var b=document.querySelector(" +
            "'[data-action=\"nav\"][data-view=\"$viewId\"]');" +
            "if(b){b.click();}else{location.hash='#/$viewId';}" +
            "var s=document.getElementById('sidebar');" +
            "if(s)s.classList.remove('open');})()"
    }

    /** JS that logs out through the panel's own logout action. */
    const val PANEL_LOGOUT_JS =
        "(function(){var b=document.querySelector('[data-action=\"logout\"]');" +
            "if(b)b.click();})()"

    /**
     * Hide only the panel's broken in-page burger + sidebar. The native
     * menu replaces them. No overlay, no hiding the WebView, no
     * touching the page's effects or animations — those layers blacked
     * the page out in 1.0.12–1.0.14 and must not come back.
     */
    const val PANEL_HIDE_DRAWER_JS =
        "(function(){if(document.getElementById('omni-native-menu'))return;" +
            "var s=document.createElement('style');s.id='omni-native-menu';" +
            "s.textContent='#burger{display:none!important}" +
            ".sidebar{display:none!important}';" +
            "document.head.appendChild(s);})()"

    /** The `omni_sid=…` pair out of a Cookie header value, or "". */
    fun sessionCookieOf(cookieHeader: String?): String =
        cookieHeader.orEmpty().split(';').map { it.trim() }
            .firstOrNull { it.startsWith("omni_sid=") && it.length > "omni_sid=".length }
            .orEmpty()

    /**
     * «اتصال داخل Omni» deep link. New panels emit a subscription link,
     * `omni://connect?sub=<url-encoded https sub URL>&label=<name>`, which
     * imports the user's subscription into Omni and does NOT connect.
     * Old panels emit `omni://connect?config=<url-encoded config>&label=<name>`,
     * which still connects that one config.
     *
     * A `sub` parameter is recognised first: when it is present the link is
     * a subscription link or junk — it never falls through to connecting a
     * `config` that happens to ride along.
     */
    fun parseOmniLink(raw: String): PanelOmniLink? {
        val params = omniConnectParams(raw) ?: return null
        if ("sub" in params) {
            return subLinkOf(params)?.let { PanelOmniLink.Subscription(it) }
        }
        return configLinkOf(params)?.let { PanelOmniLink.Config(it) }
    }

    /** The subscription of a `sub` link, or null for anything else. */
    fun parseOmniSubLink(raw: String): PanelSubLink? =
        omniConnectParams(raw)?.let { subLinkOf(it) }

    /**
     * The config of an old `config` link, or null for anything else —
     * including a `sub` link, so a caller using only this parser can never
     * turn a subscription link into a connection. The config itself must be
     * a profile link the app can dial; a bare `omni://` wrapper around junk
     * never becomes a profile.
     */
    fun parseOmniConnectLink(raw: String): PanelConfigLink? {
        val params = omniConnectParams(raw) ?: return null
        if ("sub" in params) return null
        return configLinkOf(params)
    }

    /** Query parameters of an `omni://connect?…` link; null for anything else. */
    private fun omniConnectParams(raw: String): Map<String, String>? {
        val text = raw.trim()
        val prefix = "omni://connect"
        if (!text.startsWith(prefix, ignoreCase = true)) return null
        // `omni://connectXYZ?…` is a different host, not this link.
        val rest = text.substring(prefix.length)
        if (!rest.startsWith('?')) return null
        val query = rest.substring(1)
        if (query.isBlank()) return null
        return query.split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to decodeQueryValue(it.substringAfter('='))
        }
    }

    private fun subLinkOf(params: Map<String, String>): PanelSubLink? {
        val url = params["sub"]?.trim().orEmpty()
        if (!isSubscriptionUrl(url)) return null
        val label = params["label"]?.trim().orEmpty().ifBlank { "اشتراک پنل" }
        return PanelSubLink(label = label, url = url)
    }

    private fun configLinkOf(params: Map<String, String>): PanelConfigLink? {
        val config = params["config"]?.trim().orEmpty()
        if (!isDialableConfigLink(config)) return null
        val label = params["label"]?.trim().orEmpty()
            .ifBlank { config.substringAfterLast('#').trim() }
            .ifBlank { "کانفیگ پنل" }
        return PanelConfigLink(label = label, uri = config)
    }

    /** A subscription address: http/https with a real host, nothing else. */
    fun isSubscriptionUrl(url: String): Boolean {
        val value = url.trim()
        if (value.isEmpty() || value.any { it.isWhitespace() || it.isISOControl() }) {
            return false
        }
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (uri.host.isNullOrBlank()) return false
        return uri.port == -1 || uri.port in 1..65535
    }

    /** Config schemes «اتصال داخل Omni» can turn into a profile. */
    fun isDialableConfigLink(uri: String): Boolean {
        val scheme = uri.trim().substringBefore("://", "").lowercase()
        return scheme in setOf("vless", "trojan", "wireguard", "masque", "vmess", "ss")
    }

    private fun decodeQueryValue(value: String): String = try {
        java.net.URLDecoder.decode(value, "UTF-8")
    } catch (error: Exception) {
        value
    }

    /**
     * Self-healing subscription, app side: from a subscription body
     * (plain lines or one Base64 blob) keep only dialable, de-duplicated
     * configs, healthy ones first. [healthy] carries the probe verdict per
     * config uri (true = answered, false = dead, absent = unprobed);
     * dead configs are dropped whenever at least one config is not known
     * dead, so the user is never left with an empty subscription.
     */
    fun subscriptionConfigs(
        body: String,
        healthy: Map<String, Boolean> = emptyMap(),
    ): List<PanelConfigLink> {
        val text = body.trim()
        val decoded = if (text.contains("://")) {
            text
        } else {
            runCatching {
                String(java.util.Base64.getMimeDecoder().decode(text), Charsets.UTF_8)
            }.getOrDefault(text)
        }
        val seen = mutableSetOf<String>()
        val links = decoded.lineSequence()
            .map { it.trim() }
            .filter { isDialableConfigLink(it) }
            .filter { seen.add(it.substringBefore('#')) }
            .map { uri ->
                val label = runCatching {
                    decodeQueryValue(uri.substringAfterLast('#'))
                }.getOrDefault("").trim().ifBlank { "کانفیگ اشتراک" }
                PanelConfigLink(label = label, uri = uri)
            }
            .toList()
        val alive = links.filter { healthy[it.uri] != false }
        val chosen = alive.ifEmpty { links }
        // Probed-healthy first, unprobed next; original order inside each.
        return chosen.sortedBy { if (healthy[it.uri] == true) 0 else 1 }
    }

    /**
     * Human relay/exit summary from the panel's real endpoints:
     * `/api/bridge` rows, `/api/vercel-relays` rows and `/api/mesh/board`
     * samples. Never raw JSON on screen.
     */
    fun relaySummary(
        bridges: JsonObject?,
        vercel: JsonObject?,
        mesh: JsonObject?,
    ): String {
        val lines = mutableListOf<String>()
        val bridgeRows = bridges?.arr("bridges")
        if (bridgeRows != null) {
            val ready = (0 until bridgeRows.size()).count {
                bridgeRows.objAt(it)?.str("status") == "ready"
            }
            lines += "پل‌های رله: ${bridgeRows.size()} تا، $ready تای آماده"
            for (index in 0 until minOf(bridgeRows.size(), 8)) {
                val row = bridgeRows.objAt(index) ?: continue
                val name = row.str("domain").ifBlank { row.str("platform") }
                    .ifBlank { "رله ${index + 1}" }
                lines += "• $name — ${relayStatus(row.str("status"))}"
            }
        }
        val vercelRows = vercel?.arr("relays")
        if (vercelRows != null) {
            lines += "رله‌های Vercel: ${vercelRows.size()} تا"
            for (index in 0 until minOf(vercelRows.size(), 8)) {
                val row = vercelRows.objAt(index) ?: continue
                val name = row.str("label").ifBlank { row.str("domain") }
                    .ifBlank { "رله Vercel ${index + 1}" }
                lines += "• $name"
            }
        }
        val samples = mesh?.arr("samples")
        if (samples != null && samples.size() > 0) {
            val ok = (0 until samples.size()).count {
                samples.objAt(it)?.int("ok", 0) == 1
            }
            lines += "سنجش مسیر خروج: $ok از ${samples.size()} نمونهٔ اخیر سالم"
        }
        return lines.joinToString("\n").ifBlank {
            "رله‌ای روی این پنل ثبت نشده است؛ ساخت رله از نمای کامل پنل داخل اپ انجام می‌شود."
        }
    }

    private fun relayStatus(status: String): String = when (status) {
        "ready" -> "آماده"
        "pending", "deploying", "provisioning" -> "در حال ساخت"
        "failed", "error" -> "خطا"
        "" -> "نامشخص"
        else -> status
    }

    /** Human size for quota lines. */
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes بایت"
        val units = listOf("کیلوبایت", "مگابایت", "گیگابایت", "ترابایت")
        var value = bytes.toDouble()
        var unit = "بایت"
        for (next in units) {
            if (value < 1024) break
            value /= 1024
            unit = next
        }
        return String.format(java.util.Locale.US, "%.2f %s", value, unit)
    }
}

class PanelException(message: String, val status: Int = 0) : Exception(message)
