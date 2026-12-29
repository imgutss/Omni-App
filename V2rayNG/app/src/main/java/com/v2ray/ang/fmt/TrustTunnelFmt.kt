package com.v2ray.ang.fmt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.util.Utils
import java.net.URI

/**
 * Reads and writes the `trusttunnel://` share link. TrustTunnel (AdGuard's protocol) runs on the
 * sing-box-lx sidecar built with `with_trusttunnel` (see [com.v2ray.ang.core.QuicCore]).
 *
 * Layout: `trusttunnel://username:password@host:port?sni=&quic=1&quic_congestion_control=bbr#remark`.
 * The tuning without a dedicated field travels as JSON in [ProfileItem.trusttunnelParameters].
 */
object TrustTunnelFmt {
    const val SCHEME = AppConfig.TRUSTTUNNEL

    fun parse(str: String): ProfileItem? {
        val text = str.trim()
        if (!text.lowercase().startsWith(SCHEME)) return null
        return try {
            val uri = URI(Utils.fixIllegalUrl(text))
            val config = ProfileItem.create(EConfigType.TRUSTTUNNEL)
            config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).ifEmpty { "none" }
            config.server = uri.idnHost
            config.serverPort = (if (uri.port > 0) uri.port else AppConfig.DEFAULT_PORT).toString()
            val userInfo = uri.userInfo.orEmpty()
            val separator = userInfo.indexOf(':')
            if (separator >= 0) {
                config.username = userInfo.substring(0, separator)
                config.password = userInfo.substring(separator + 1)
            } else {
                config.username = userInfo
            }
            config.security = AppConfig.TLS
            val query = TuicFmt.queryParams(uri)
            config.sni = query["sni"]?.nullIfBlank()
            config.alpn = query["alpn"]?.nullIfBlank()
            config.insecure = query["insecure"] == "1" || query["allow_insecure"] == "1" ||
                query["allowInsecure"] == "1"
            val params = JsonObject()
            query["quic"]?.nullIfBlank()?.let { params.addProperty("quic", it == "1" || it.equals("true", true)) }
            query["quic_congestion_control"]?.nullIfBlank()?.let { params.addProperty("quic_congestion_control", it) }
            query["health_check"]?.nullIfBlank()?.let {
                params.addProperty("health_check", it == "1" || it.equals("true", true))
            }
            if (params.size() > 0) config.trusttunnelParameters = params.toString()
            config
        } catch (_: Exception) {
            null
        }
    }

    fun toUri(config: ProfileItem): String {
        val query = linkedMapOf<String, String>()
        config.sni?.nullIfBlank()?.let { query["sni"] = it }
        config.alpn?.nullIfBlank()?.let { query["alpn"] = it }
        query["insecure"] = if (config.insecure == true) "1" else "0"
        val params = runCatching {
            JsonParser.parseString(config.trusttunnelParameters.orEmpty()).asJsonObject
        }.getOrNull()
        params?.entrySet()?.forEach { (key, value) ->
            if (value.isJsonPrimitive) query[key] = value.asString
        }
        val userInfo = "${Utils.encodeURIComponent(config.username.orEmpty())}:" +
            Utils.encodeURIComponent(config.password.orEmpty())
        return TuicFmt.buildUri(SCHEME, userInfo, config, query)
    }
}
