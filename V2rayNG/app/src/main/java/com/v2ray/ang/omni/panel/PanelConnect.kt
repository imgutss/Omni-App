package com.v2ray.ang.omni.panel

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import com.v2ray.ang.fmt.ShadowsocksFmt
import com.v2ray.ang.fmt.TrojanFmt
import com.v2ray.ang.fmt.VmessFmt
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.fmt.WireguardFmt
import com.v2ray.ang.omni.engines.EngineProfiles
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder

/**
 * «اتصال در Omni»: a config the panel built becomes an ordinary Omni profile
 * and connects through the normal service — no link copying. WARP and MASQUE
 * studio output lands the same way, on the engines the app already dials
 * (WireGuard / MASQUE profiles), and the screen still proves real traffic
 * before it says «وصل شد».
 */
internal object PanelConnect {

    const val GROUP_NAME = "پنل من"

    /** Parses one panel config link into a stored profile; returns its guid. */
    fun saveLink(link: PanelConfigLink): String {
        val profile = parseLink(link.uri)
            ?: throw PanelException("این کانفیگ پنل در اپ قابل خواندن نیست: ${link.label}")
        if (profile.remarks.isBlank() || profile.remarks == "none") {
            profile.remarks = link.label
        }
        return EngineProfiles.saveProfile(GROUP_NAME, profile)
            .ifBlank { throw PanelException("پروفایل کانفیگ ذخیره نشد") }
    }

    fun parseLink(uri: String): ProfileItem? {
        val text = uri.trim()
        return when {
            text.startsWith("vless://", ignoreCase = true) ->
                runCatching { VlessFmt.parse(text) }.getOrNull()
            text.startsWith("trojan://", ignoreCase = true) ->
                runCatching { TrojanFmt.parse(text) }.getOrNull()
            text.startsWith("vmess://", ignoreCase = true) ->
                runCatching { VmessFmt.parse(text) }.getOrNull()
            text.startsWith("ss://", ignoreCase = true) ->
                runCatching { ShadowsocksFmt.parse(text) }.getOrNull()
            text.startsWith("wireguard://", ignoreCase = true) ->
                runCatching { WireguardFmt.parse(text) }.getOrNull()
            text.startsWith("masque://", ignoreCase = true) ->
                parseMasqueLink(text)
            else -> null
        }
    }

    /**
     * The panel's MASQUE link shape (`client=rocket`):
     * `masque://server:port?publicKey=…&privateKey=…&ip=…&dns=…&sni=…#name`.
     * The app's own MASQUE parser wants the secret as user-info, so the
     * fields are mapped onto the profile directly.
     */
    fun parseMasqueLink(text: String): ProfileItem? = runCatching {
        val uri = URI(text)
        val query = (uri.rawQuery ?: "").split('&')
            .filter { it.contains('=') }
            .associate {
                it.substringBefore('=') to
                    URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
        val privateKey = query["privateKey"].orEmpty()
        val publicKey = query["publicKey"].orEmpty()
        val ip = query["ip"].orEmpty()
        if (privateKey.isBlank() || publicKey.isBlank() || ip.isBlank()) return null
        val config = ProfileItem.create(EConfigType.MASQUE)
        config.remarks = URLDecoder.decode(uri.fragment.orEmpty(), "UTF-8")
            .ifBlank { "MASQUE پنل" }
        config.server = uri.host
        config.serverPort = (if (uri.port > 0) uri.port else 443).toString()
        config.secretKey = privateKey
        config.publicKey = publicKey
        config.localAddress = if ('/' in ip) ip else "$ip/32"
        config.remoteDNS = query["dns"]?.substringBefore(',')?.trim().orEmpty()
            .ifBlank { "1.1.1.1" }
        config.sni = query["sni"]?.takeIf { it.isNotBlank() }
            ?: "consumer-masque.cloudflareclient.com"
        config.security = AppConfig.TLS
        config.network = NetworkType.MASQUE.type
        config.insecure = false
        config.alpn = "h2"
        config
    }.getOrNull()

    /**
     * A WireGuard profile from the panel's WARP account, with the panel's
     * own defaults (peer key, endpoint, reserved) when the account does not
     * carry its own.
     */
    fun warpProfile(account: JsonObject): ProfileItem {
        val privateKey = account.str("privateKey")
        if (privateKey.isBlank()) {
            throw PanelException("حساب WARP پنل کلید معتبر ندارد؛ اول کلید بسازید")
        }
        val v4 = account.str("v4").ifBlank { "172.16.0.2" }
        val v6 = account.str("v6")
        val reservedElement = account.get("reserved")
        val reserved = when {
            reservedElement?.isJsonArray == true ->
                (0 until reservedElement.asJsonArray.size()).joinToString(",") {
                    reservedElement.asJsonArray.get(it).asInt.toString()
                }
            reservedElement?.isJsonPrimitive == true ->
                reservedElement.asString.takeIf { it.isNotBlank() } ?: "157,13,43"
            else -> "157,13,43"
        }
        val config = ProfileItem.create(EConfigType.WIREGUARD)
        config.remarks = "WARP پنل"
        config.server = "162.159.192.1"
        config.serverPort = "2408"
        config.secretKey = privateKey
        config.publicKey = account.str("peerPublicKey")
            .ifBlank { "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=" }
        config.localAddress = buildString {
            append(if ('/' in v4) v4 else "$v4/32")
            if (v6.isNotBlank()) {
                append(",")
                append(if ('/' in v6) v6 else "$v6/128")
            }
        }
        config.mtu = account.int("mtu", 1280).takeIf { it in 576..9000 } ?: 1280
        config.remoteDNS = "1.1.1.1"
        config.reserved = reserved
        return config
    }

    fun saveWarp(account: JsonObject): String =
        EngineProfiles.saveProfile(GROUP_NAME, warpProfile(account))
            .ifBlank { throw PanelException("پروفایل WARP ذخیره نشد") }

    /**
     * Self-healing subscription, app side: probe every config endpoint
     * (TCP connect to its server:port) so dead configs can be dropped
     * before choosing. A config whose endpoint cannot be parsed counts
     * as unprobed, never as dead.
     */
    suspend fun healthyMap(links: List<PanelConfigLink>): Map<String, Boolean> =
        coroutineScope {
            links.map { link ->
                async(Dispatchers.IO) {
                    val endpoint = endpointOf(link.uri)
                    if (endpoint == null) {
                        link.uri to null
                    } else {
                        link.uri to runCatching {
                            Socket().use { socket ->
                                socket.connect(
                                    InetSocketAddress(endpoint.first, endpoint.second),
                                    2_500,
                                )
                            }
                            true
                        }.getOrDefault(false)
                    }
                }
            }.awaitAll()
                .mapNotNull { (uri, healthy) -> healthy?.let { uri to it } }
                .toMap()
        }

    /** server:port of a config link, or null when it carries neither. */
    internal fun endpointOf(uri: String): Pair<String, Int>? = runCatching {
        val parsed = URI(uri.trim())
        val host = parsed.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (parsed.port > 0) parsed.port else 443
        host to port
    }.getOrNull()

    /** First MASQUE link out of a generate response, saved as a profile. */
    fun saveMasqueGenerated(payload: JsonObject): String {
        val text = payload.str("text")
        val link = text.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("masque://", ignoreCase = true) }
            ?: throw PanelException("پنل لینک MASQUE برنگرداند")
        val profile = parseMasqueLink(link)
            ?: throw PanelException("لینک MASQUE پنل در اپ قابل خواندن نیست")
        return EngineProfiles.saveProfile(GROUP_NAME, profile)
            .ifBlank { throw PanelException("پروفایل MASQUE ذخیره نشد") }
    }
}
