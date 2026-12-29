package com.v2ray.ang.fmt

import java.net.URI

/**
 * Detection for WireGuard links/configs carrying junk-packet obfuscation
 * parameters (jc/jmin/…/i5). That protocol is no longer supported, and
 * such a link or .conf must be refused outright — importing it as plain
 * WireGuard would silently drop the obfuscation its server expects.
 */
object RetiredProtocol {
    private val junkKeys = setOf(
        "jc", "jmin", "jmax", "s1", "s2", "s3", "s4",
        "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
    )

    fun hasJunkParametersConf(text: String): Boolean = text.lineSequence().any {
        it.substringBefore('=').trim().lowercase() in junkKeys
    }

    fun hasJunkParametersUri(text: String): Boolean =
        runCatching {
            URI(text).rawQuery.orEmpty().split('&').any {
                it.substringBefore('=').lowercase() in junkKeys
            }
        }.getOrDefault(false)

    /** True when a sing-box WireGuard endpoint object carries junk keys. */
    fun hasJunkParametersEndpoint(keys: Set<String>): Boolean =
        keys.any { it.lowercase() in junkKeys || it.lowercase() == "header_protection_key" }
}
