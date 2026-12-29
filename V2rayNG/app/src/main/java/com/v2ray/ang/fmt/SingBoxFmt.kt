package com.v2ray.ang.fmt

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType

/**
 * Imports a sing-box JSON configuration into Omni profiles by reading its `outbounds` (and the
 * `endpoints` a WireGuard profile lives in). Each outbound becomes a profile of the
 * matching protocol; the QUIC family Omni runs on sidecars (TUIC, NaiveProxy) is included. Outbound
 * types Omni cannot run are skipped. Inbounds, routing and DNS are ignored: Omni rebuilds those.
 */
object SingBoxFmt {

    /** True when [text] is a sing-box JSON document (has outbounds/endpoints with a type field). */
    fun looksLikeSingBox(text: String): Boolean {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{")) return false
        if (!trimmed.contains("\"outbounds\"") && !trimmed.contains("\"endpoints\"")) return false
        // A V2Ray/Xray custom config also has outbounds; tell them apart by the sing-box shape.
        val root = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return false
        val outbounds = root.array("outbounds") ?: root.array("endpoints") ?: return false
        return outbounds.any { it is JsonObject && it.string("type") != null && it.string("protocol") == null }
    }

    fun parse(text: String): List<ProfileItem> {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return emptyList()
        val entries = buildList {
            root.array("outbounds")?.forEach { add(it) }
            root.array("endpoints")?.forEach { add(it) }
        }
        return entries.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            runCatching { outboundToProfile(obj) }.getOrNull()
        }
    }

    private fun outboundToProfile(obj: JsonObject): ProfileItem? {
        val type = obj.string("type")?.lowercase() ?: return null
        val configType = when (type) {
            "shadowsocks" -> EConfigType.SHADOWSOCKS
            "vmess" -> EConfigType.VMESS
            "vless" -> EConfigType.VLESS
            "trojan" -> EConfigType.TROJAN
            "socks" -> EConfigType.SOCKS
            "http" -> EConfigType.HTTP
            "hysteria2" -> EConfigType.HYSTERIA2
            "tuic" -> EConfigType.TUIC
            "anytls" -> EConfigType.ANYTLS
            "trusttunnel" -> EConfigType.TRUSTTUNNEL
            // A WireGuard endpoint carrying junk-obfuscation keys is
            // skipped, never imported as plain WireGuard.
            "wireguard" -> if (RetiredProtocol.hasJunkParametersEndpoint(obj.keySet())) {
                return null
            } else {
                EConfigType.WIREGUARD
            }
            "openvpn-client" -> EConfigType.OPENVPN
            else -> return null
        }
        // A WireGuard endpoint names its server in the first peer, not at the root.
        val firstPeer = obj.array("peers")?.firstOrNull() as? JsonObject
        val server = obj.string("server") ?: firstPeer?.string("address")
        val port = obj.int("server_port") ?: firstPeer?.int("port")
        if (server.isNullOrBlank() || port == null) return null
        val config = ProfileItem.create(configType)
        // A profile that arrived as sing-box JSON keeps sing-box as its core,
        // so what imported is what dials; the editor can switch it to Xray.
        if (configType in com.v2ray.ang.core.QuicCore.SINGBOX_CAPABLE) {
            config.coreEngine = "singbox"
        }
        config.remarks = obj.string("tag") ?: "$server:$port"
        config.server = server
        config.serverPort = port.toString()

        when (configType) {
            EConfigType.SHADOWSOCKS -> {
                config.method = obj.string("method")
                config.password = obj.string("password")
            }
            EConfigType.VMESS -> {
                config.password = obj.string("uuid")
                config.method = obj.string("security") ?: "auto"
                applyTransport(config, obj.obj("transport"))
                applyTls(config, obj.obj("tls"))
            }
            EConfigType.VLESS -> {
                config.password = obj.string("uuid")
                config.method = "none"
                config.flow = obj.string("flow")
                applyTransport(config, obj.obj("transport"))
                applyTls(config, obj.obj("tls"))
            }
            EConfigType.TROJAN -> {
                config.password = obj.string("password")
                applyTransport(config, obj.obj("transport"))
                applyTls(config, obj.obj("tls"))
            }
            EConfigType.SOCKS, EConfigType.HTTP -> {
                config.username = obj.string("username")
                config.password = obj.string("password")
                if (configType == EConfigType.HTTP) applyTls(config, obj.obj("tls"))
            }
            EConfigType.HYSTERIA2 -> {
                config.password = obj.string("password")
                config.security = AppConfig.TLS
                val tls = obj.obj("tls")
                config.sni = tls?.string("server_name")
                config.insecure = tls?.bool("insecure") ?: false
                config.alpn = tls?.array("alpn")?.joinToString(",") { it.asString }
                config.obfsPassword = obj.obj("obfs")?.string("password")
                obj.int("up_mbps")?.let { config.bandwidthUp = it.toString() }
                obj.int("down_mbps")?.let { config.bandwidthDown = it.toString() }
            }
            EConfigType.TUIC -> {
                config.username = obj.string("uuid")
                config.password = obj.string("password")
                config.security = AppConfig.TLS
                val tls = obj.obj("tls")
                config.sni = tls?.string("server_name")
                config.insecure = tls?.bool("insecure") ?: false
                config.alpn = tls?.array("alpn")?.joinToString(",") { it.asString } ?: "h3"
                val params = JsonObject()
                obj.string("congestion_control")?.let { params.addProperty("congestion_control", it) }
                obj.string("udp_relay_mode")?.let { params.addProperty("udp_relay_mode", it) }
                obj.bool("zero_rtt_handshake")?.let { params.addProperty("zero_rtt_handshake", it) }
                if (params.size() > 0) config.tuicParameters = params.toString()
            }
            EConfigType.ANYTLS -> {
                config.password = obj.string("password")
                config.security = AppConfig.TLS
                val tls = obj.obj("tls")
                config.sni = tls?.string("server_name")
                config.insecure = tls?.bool("insecure") ?: false
                config.alpn = tls?.array("alpn")?.joinToString(",") { it.asString }
            }
            EConfigType.TRUSTTUNNEL -> {
                config.username = obj.string("username")
                config.password = obj.string("password")
                config.security = AppConfig.TLS
                val tls = obj.obj("tls")
                config.sni = tls?.string("server_name")
                config.insecure = tls?.bool("insecure") ?: false
                config.alpn = tls?.array("alpn")?.joinToString(",") { it.asString }
                val params = JsonObject()
                obj.bool("quic")?.let { params.addProperty("quic", it) }
                obj.string("quic_congestion_control")?.let { params.addProperty("quic_congestion_control", it) }
                obj.bool("health_check")?.let { params.addProperty("health_check", it) }
                if (params.size() > 0) config.trusttunnelParameters = params.toString()
            }
            EConfigType.WIREGUARD -> {
                config.secretKey = obj.string("private_key")
                config.localAddress = obj.array("address")?.joinToString(",") { it.asString }
                    ?: AppConfig.WIREGUARD_LOCAL_ADDRESS_V4
                config.mtu = obj.int("mtu") ?: 1420
                val peer = obj.array("peers")?.firstOrNull() as? JsonObject
                if (peer != null) {
                    config.publicKey = peer.string("public_key")
                    config.preSharedKey = peer.string("pre_shared_key")
                    config.reserved = peer.array("reserved")?.joinToString(",") { it.asInt.toString() } ?: "0,0,0"
                    // The endpoint names its peer separately; a sing-box outbound carries server/server_port.
                    if (config.server.isNullOrBlank()) config.server = peer.string("address")
                    peer.int("port")?.let { config.serverPort = it.toString() }
                    peer.get("persistent_keepalive_interval")?.let { keepalive ->
                        val params = JsonObject()
                        params.add("persistent_keepalive_interval", keepalive.deepCopy())
                        config.wireguardParameters = params.toString()
                    }
                }
            }
            EConfigType.OPENVPN -> {
                // Rebuild the .ovpn text the endpoint builder translates back,
                // keeping the certificate material the JSON carried.
                config.username = obj.string("username")
                config.password = obj.string("password")
                config.openvpnConfig = endpointToOvpn(obj, server, port)
                    ?: return null
            }
            else -> return null
        }
        return config
    }

    /** The `.ovpn` text equivalent of a sing-box openvpn-client endpoint. */
    private fun endpointToOvpn(obj: JsonObject, server: String, port: Int): String? {
        val tls = obj.obj("tls")
        val ca = tls?.array("certificate")?.joinToString("\n") { it.asString }
        if (ca.isNullOrBlank() && obj.array("static_key") == null) return null
        return buildString {
            appendLine("client")
            appendLine("dev tun")
            appendLine("proto ${obj.string("network") ?: "udp"}")
            val servers = obj.array("servers")
            if (servers != null && servers.size() > 0) {
                servers.forEach { element ->
                    val entry = element as? JsonObject ?: return@forEach
                    appendLine(
                        "remote ${entry.string("server")} ${entry.int("server_port") ?: port} " +
                            (entry.string("network") ?: "udp")
                    )
                }
            } else {
                appendLine("remote $server $port")
            }
            if (obj.bool("remote_random") == true) appendLine("remote-random")
            obj.string("cipher")?.let { appendLine("cipher $it") }
            obj.array("data_ciphers")?.let { ciphers ->
                appendLine("data-ciphers " + ciphers.joinToString(":") { it.asString })
            }
            obj.string("auth")?.let { appendLine("auth $it") }
            appendLine("auth-user-pass")
            if (!ca.isNullOrBlank()) {
                appendLine("<ca>"); appendLine(ca); appendLine("</ca>")
            }
            tls?.array("client_certificate")?.joinToString("\n") { it.asString }
                ?.takeIf { it.isNotBlank() }?.let {
                    appendLine("<cert>"); appendLine(it); appendLine("</cert>")
                }
            tls?.array("client_key")?.joinToString("\n") { it.asString }
                ?.takeIf { it.isNotBlank() }?.let {
                    appendLine("<key>"); appendLine(it); appendLine("</key>")
                }
            val wrap = tls?.obj("control_wrap")
            val wrapKey = wrap?.array("key")?.joinToString("\n") { it.asString }
            if (!wrapKey.isNullOrBlank()) {
                when (wrap.string("type")) {
                    "tls_crypt" -> {
                        appendLine("<tls-crypt>"); appendLine(wrapKey); appendLine("</tls-crypt>")
                    }
                    "tls_auth" -> {
                        appendLine("<tls-auth>"); appendLine(wrapKey); appendLine("</tls-auth>")
                        appendLine(
                            "key-direction " +
                                if (wrap.string("direction") == "server") "0" else "1"
                        )
                    }
                }
            }
            obj.array("static_key")?.joinToString("\n") { it.asString }
                ?.takeIf { it.isNotBlank() }?.let {
                    appendLine("<secret>"); appendLine(it); appendLine("</secret>")
                }
        }
    }

    private fun applyTransport(config: ProfileItem, transport: JsonObject?) {
        if (transport == null) {
            config.network = NetworkType.TCP.type
            return
        }
        when (transport.string("type")?.lowercase()) {
            "ws" -> {
                config.network = NetworkType.WS.type
                config.path = transport.string("path")
                config.host = transport.obj("headers")?.string("Host")
            }
            "grpc" -> {
                config.network = NetworkType.GRPC.type
                config.serviceName = transport.string("service_name")
            }
            "http" -> {
                config.network = NetworkType.H2.type
                config.path = transport.string("path")
                config.host = transport.array("host")?.firstOrNull()?.asString
            }
            "httpupgrade" -> {
                config.network = NetworkType.HTTP_UPGRADE.type
                config.path = transport.string("path")
                config.host = transport.string("host")
            }
            "xhttp", "splithttp" -> {
                // sing-box-lx XHTTP transport: host/path/mode are profile fields,
                // every other field (x_padding_bytes, xmux, session placement, ...)
                // is kept verbatim as the profile's xhttp extra JSON, which the
                // sing-box sidecar config builder reads back in either spelling.
                config.network = NetworkType.XHTTP.type
                config.path = transport.string("path")
                config.host = transport.string("host")
                    ?: transport.obj("headers")?.string("Host")
                    ?: transport.obj("headers")?.string("host")
                config.xhttpMode = transport.string("mode")
                val extra = JsonObject()
                transport.entrySet().forEach { (key, value) ->
                    if (key !in setOf("type", "host", "path", "mode")) {
                        extra.add(key, value.deepCopy())
                    }
                }
                if (extra.size() > 0) config.xhttpExtra = extra.toString()
            }
            else -> config.network = NetworkType.TCP.type
        }
    }

    private fun applyTls(config: ProfileItem, tls: JsonObject?) {
        if (tls == null || tls.bool("enabled") != true) {
            config.security = null
            return
        }
        val reality = tls.obj("reality")
        if (reality?.bool("enabled") == true) {
            config.security = AppConfig.REALITY
            config.publicKey = reality.string("public_key")
            config.shortId = reality.string("short_id")
        } else {
            config.security = AppConfig.TLS
        }
        config.sni = tls.string("server_name")
        config.insecure = tls.bool("insecure") ?: false
        config.alpn = tls.array("alpn")?.joinToString(",") { it.asString }
        config.fingerPrint = tls.obj("utls")?.string("fingerprint")
    }

    // ── tolerant JSON accessors ─────────────────────────────────────────────────────────────────

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.array(key: String): JsonArray? = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
}
