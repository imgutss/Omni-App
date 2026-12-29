package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.util.Utils
import java.net.URI

/**
 * Reads and writes the `anytls://` share link. AnyTLS runs on the sing-box sidecar
 * (see [com.v2ray.ang.core.QuicCore]); the password is the only credential.
 *
 * Layout: `anytls://password@host:port?sni=&alpn=&insecure=1#remark`.
 */
object AnyTlsFmt {
    const val SCHEME = AppConfig.ANYTLS

    fun parse(str: String): ProfileItem? {
        val text = str.trim()
        if (!text.lowercase().startsWith(SCHEME)) return null
        return try {
            val uri = URI(Utils.fixIllegalUrl(text))
            val config = ProfileItem.create(EConfigType.ANYTLS)
            config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).ifEmpty { "none" }
            config.server = uri.idnHost
            config.serverPort = (if (uri.port > 0) uri.port else AppConfig.DEFAULT_PORT).toString()
            config.password = Utils.decodeURIComponent(uri.userInfo.orEmpty())
            config.security = AppConfig.TLS
            val query = TuicFmt.queryParams(uri)
            config.sni = query["sni"]?.nullIfBlank()
            config.alpn = query["alpn"]?.nullIfBlank()
            config.insecure = query["insecure"] == "1" || query["allow_insecure"] == "1" ||
                query["allowInsecure"] == "1"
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
        return TuicFmt.buildUri(
            SCHEME, Utils.encodeURIComponent(config.password.orEmpty()), config, query
        )
    }
}
