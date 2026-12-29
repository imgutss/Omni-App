package com.v2ray.ang.fmt

import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.util.Utils
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Share links for the sidecar engines: Omni's own `byedpi://`, `geph://`
 * and `lantern://` for the engines that bring their own servers or none.
 * OpenVPN profiles travel as the `.ovpn` text itself, not as a link.
 */
object EngineFmt {

    // ── ByeDPI / Geph / Lantern (Omni links; these engines need no server) ──────
    // byedpi://<url-encoded ciadpi args>#remark
    // geph://username:password?exit=auto#remark   (or geph://secret?secret=...)
    // lantern://?country=ir#remark

    fun parseByedpi(str: String): ProfileItem? {
        val text = str.trim()
        if (!text.lowercase().startsWith(AppConfig.BYEDPI)) return null
        val body = text.substring(AppConfig.BYEDPI.length)
        val config = ProfileItem.create(EConfigType.BYEDPI)
        config.remarks = Utils.decodeURIComponent(body.substringAfter('#', "")).ifEmpty { "ByeDPI" }
        config.server = AppConfig.LOOPBACK
        config.serverPort = "1080"
        config.engineParameters =
            URLDecoder.decode(body.substringBefore('#'), "UTF-8").nullIfBlank()
        return config
    }

    fun byedpiToUri(config: ProfileItem): String =
        AppConfig.BYEDPI + URLEncoder.encode(config.engineParameters.orEmpty(), "UTF-8") +
            "#" + Utils.encodeURIComponent(config.remarks)

    fun parseGeph(str: String): ProfileItem? {
        val text = str.trim()
        if (!text.lowercase().startsWith(AppConfig.GEPH)) return null
        return try {
            val uri = URI(Utils.fixIllegalUrl(text))
            val config = ProfileItem.create(EConfigType.GEPH)
            config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).ifEmpty { "Geph" }
            config.server = "geph.io"
            config.serverPort = "443"
            val userInfo = uri.userInfo.orEmpty()
            if (userInfo.contains(':')) {
                config.username = Utils.decodeURIComponent(userInfo.substringBefore(':'))
                config.password = Utils.decodeURIComponent(userInfo.substringAfter(':'))
            }
            val query = TuicFmt.queryParams(uri)
            val extra = JsonObject()
            query["exit"]?.nullIfBlank()?.let { extra.addProperty("exit", it) }
            query["secret"]?.nullIfBlank()?.let { extra.addProperty("secret", it) }
            if (extra.size() > 0) config.engineParameters = extra.toString()
            config
        } catch (_: Exception) {
            null
        }
    }

    fun gephToUri(config: ProfileItem): String {
        val params = runCatching {
            com.google.gson.JsonParser.parseString(config.engineParameters.orEmpty()).asJsonObject
        }.getOrNull()
        val query = linkedMapOf<String, String>()
        params?.get("exit")?.takeIf { it.isJsonPrimitive }?.asString?.let { query["exit"] = it }
        params?.get("secret")?.takeIf { it.isJsonPrimitive }?.asString
            ?.let { query["secret"] = it }
        val user = if (config.username.isNullOrBlank()) "" else
            "${Utils.encodeURIComponent(config.username.orEmpty())}:" +
                Utils.encodeURIComponent(config.password.orEmpty()) + "@"
        val queryText = query.entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        return AppConfig.GEPH + user + "geph.io" +
            (if (queryText.isEmpty()) "" else "?$queryText") +
            "#" + Utils.encodeURIComponent(config.remarks)
    }

    fun parseLantern(str: String): ProfileItem? {
        val text = str.trim()
        if (!text.lowercase().startsWith(AppConfig.LANTERN)) return null
        return try {
            val uri = URI(Utils.fixIllegalUrl(text))
            val config = ProfileItem.create(EConfigType.LANTERN)
            config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).ifEmpty { "Lantern" }
            config.server = "lantern.io"
            config.serverPort = "443"
            val query = TuicFmt.queryParams(uri)
            val extra = JsonObject()
            query["country"]?.nullIfBlank()?.let { extra.addProperty("country", it) }
            if (extra.size() > 0) config.engineParameters = extra.toString()
            config
        } catch (_: Exception) {
            null
        }
    }

    fun lanternToUri(config: ProfileItem): String {
        val params = runCatching {
            com.google.gson.JsonParser.parseString(config.engineParameters.orEmpty()).asJsonObject
        }.getOrNull()
        val country = params?.get("country")?.takeIf { it.isJsonPrimitive }?.asString
        return AppConfig.LANTERN + (country?.let { "?country=$it" } ?: "") +
            "#" + Utils.encodeURIComponent(config.remarks)
    }
}
