package com.v2ray.ang.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import java.security.MessageDigest

/**
 * Validated inputs and the loopback topology of one QUIC-family sidecar session.
 *
 * Three protocols Xray itself cannot speak ride a native client of their own that opens a SOCKS5
 * listener on the loopback; Xray dials that listener as an ordinary SOCKS outbound, exactly as it
 * dials GUTS, DNSTT and MasterDNS:
 *
 *  - TUIC v5, AnyTLS and TrustTunnel run on a sing-box client (WireGuard
 *    and imported OpenVPN profiles as its endpoints), and so does VLESS
 *    over XHTTP+REALITY, whose transport and REALITY handshake the
 *    sing-box-lx build carries behind `with_xhttp`; NaiveProxy uses the official Chromium binary;
 *  - ShadowQUIC runs on the official shadowquic client, tuned for gaming by default.
 *
 * The client is told where to protect its sockets through an abstract-namespace Unix socket (see
 * [SidecarProtectServer]); without it the client's own calls would be routed back into the VPN it
 * feeds. Everything secret stays in the profile and in the private session directory, never on a
 * command line.
 */
data class QuicCore(
    val engine: Engine,
    val port: Int,
    val profile: ProfileItem,
) {
    init {
        require(port in 1024..65534) { "Invalid QUIC sidecar listen port" }
    }

    enum class Engine(val binaryName: String, val configName: String) {
        SING_BOX("libsingbox.so", "config.json"),
        SHADOW_QUIC("libshadowquic.so", "config.yaml"),
        NAIVE("libnaive.so", "config.json"),
        BYEDPI("libbyedpi.so", "byedpi.args"),
        GEPH("libgeph.so", "geph.yaml"),
        LANTERN("liblantern.so", "lantern.env"),
    }

    /**
     * Every loopback port the session reserves: the client's SOCKS5 listener
     * and the auxiliary listeners the configs actually open beside it (only
     * Geph's HTTP proxy on port+2; Geph's control listener is null). A
     * session that only checked [port] could
     * still die at startup because an orphan of the previous session held
     * an auxiliary port.
     */
    val sessionPorts: List<Int>
        get() = when (engine) {
            // Geph control is null; only the ports the configs actually
            // open are reserved.
            Engine.GEPH -> listOf(port, port + 2)
            else -> listOf(port)
        }

    /** Stable identity for matching a live process without logging a credential. */
    val identity: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(configText(null).toByteArray(Charsets.UTF_8))
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** What the editor reports about a profile; the order is the order the screen checks in. */
    enum class Problem { SERVER_MISSING, PORT_INVALID, CREDENTIALS_MISSING, KEYS_MISSING, ADDRESS_MISSING, PARAMS_INVALID }

    /** A log line of the client with its secrets taken out, in case an engine ever echoes them. */
    fun redact(text: String): String {
        var out = text.replace(Regex("(?i)(https?://)[^/\\s@]+@")) { "${it.groupValues[1]}$REDACTED@" }
        secrets().forEach { secret ->
            if (secret.length >= 4) out = out.replace(secret, REDACTED)
            val encoded = java.net.URLEncoder.encode(secret, "UTF-8").replace("+", "%20")
            if (encoded.length >= 4) out = out.replace(encoded, REDACTED)
        }
        return out
    }

    private fun secrets(): List<String> = buildList {
        profile.password?.takeIf { it.isNotBlank() }?.let(::add)
        profile.username?.takeIf { it.isNotBlank() }?.let(::add)
        profile.secretKey?.takeIf { it.isNotBlank() }?.let(::add)
        profile.preSharedKey?.takeIf { it.isNotBlank() }?.let(::add)
        profile.engineParameters?.takeIf { it.isNotBlank() }?.let(::add)
    }

    /** The full client configuration, with [protectPath] wired in when the VPN owns socket protection. */
    fun configText(protectPath: String?, naiveBridgePort: Int = port + 1): String = when (engine) {
        Engine.SING_BOX -> singBoxConfig(protectPath)
        Engine.SHADOW_QUIC -> shadowQuicConfig(protectPath)
        Engine.NAIVE -> naiveConfig(naiveBridgePort)
        Engine.BYEDPI -> byedpiArgs().joinToString(" ")
        Engine.GEPH -> gephConfig()
        Engine.LANTERN -> lanternConfig()
    }

    /** Extra environment the spawned client needs; empty for most engines. */
    fun environment(configFilePath: String, sessionDirPath: String): Map<String, String> = when (engine) {
        Engine.LANTERN -> buildMap {
            put("OMNI_LANTERN_SOCKS", "${AppConfig.LOOPBACK}:$port")
            put("OMNI_LANTERN_DATA", sessionDirPath)
            paramsObject(profile.engineParameters).string("country")?.let {
                put("OMNI_LANTERN_COUNTRY", it)
            }
        }
        else -> emptyMap()
    }

    /** Command-line arguments after the binary path, per engine. */
    fun arguments(binary: String, configFilePath: String, sessionDirPath: String): List<String> = when (engine) {
        Engine.SING_BOX -> listOf(binary, "run", "-c", configFilePath, "-D", sessionDirPath, "--disable-color")
        Engine.SHADOW_QUIC -> listOf(binary, "-c", configFilePath)
        Engine.NAIVE -> listOf(binary, configFilePath)
        Engine.BYEDPI -> listOf(binary, "-i", AppConfig.LOOPBACK, "-p", port.toString()) + byedpiArgs()
        Engine.GEPH -> listOf(binary, "-c", configFilePath)
        Engine.LANTERN -> listOf(binary)
    }

    // ── sing-box (TUIC v5 / AnyTLS / TrustTunnel / WireGuard / OpenVPN) ─────────────────────────

    private fun singBoxConfig(protectPath: String?): String {
        val root = JsonObject()
        root.add("log", JsonObject().apply {
            // OpenVPN sessions fail inside the handshake (auth, TLS cipher,
            // control channel), and sing-openvpn logs the session's own
            // failure reason at debug only: at "info" the screen could
            // only report the proof probe's "closed pipe", which is a
            // symptom, never the cause. Debug keeps the real reason for
            // the status line; every other profile keeps the quiet level.
            addProperty(
                "level",
                if (profile.configType == EConfigType.OPENVPN) "debug" else "warn",
            )
            addProperty("timestamp", true)
        })
        root.add("inbounds", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("type", "mixed")
                addProperty("tag", IN_TAG)
                addProperty("listen", AppConfig.LOOPBACK)
                addProperty("listen_port", port)
            })
        })
        if (profile.configType == EConfigType.WIREGUARD) {
            // WireGuard is an endpoint, not an outbound; routing final may name one.
            root.add("endpoints", JsonArray().apply { add(wireguardEndpoint(protectPath)) })
        } else if (profile.configType == EConfigType.OPENVPN) {
            // OpenVPN is an endpoint too; its .ovpn text is translated by OpenVpnFmt.
            root.add("endpoints", JsonArray().apply {
                add(
                    com.v2ray.ang.fmt.OpenVpnFmt.endpoint(profile, OUT_TAG, protectPath)
                        ?: error("OpenVPN profile has no usable configuration")
                )
            })
        } else {
            root.add("outbounds", JsonArray().apply {
                add(
                    when (profile.configType) {
                        EConfigType.ANYTLS -> anyTlsOutbound(protectPath)
                        EConfigType.TRUSTTUNNEL -> trustTunnelOutbound(protectPath)
                        EConfigType.TUIC -> tuicOutbound(protectPath)
                        // Everything both cores speak, when sing-box is the chosen
                        // (or the only possible) engine: VMess, VLESS with every
                        // transport including XHTTP, Trojan, Shadowsocks, SOCKS,
                        // HTTP and Hysteria2, with TLS or REALITY as profiled.
                        else -> singBoxProtocolOutbound(protectPath)
                    }
                )
            })
        }
        // The sidecar must resolve server hostnames itself (WireGuard peer,
        // OpenVPN remote, TUIC/AnyTLS server). Without a dns section sing-box
        // falls back to the system resolver, which on Android from a spawned
        // Go process has no /etc/resolv.conf and dies on 127.0.0.1:53 — the
        // handshake never starts and the delay test reports "closed pipe".
        // DoH by IP needs no bootstrap lookup; the TLS name is still checked.
        // The DoH sockets themselves must be protected like the outbound's:
        // without protect_path they are routed into the VPN this sidecar
        // feeds, so resolving the proof destination (or a remote host name)
        // loops through a tunnel that is not up yet and dies silently.
        root.add("dns", JsonObject().apply {
            add("servers", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "https")
                    addProperty("tag", "omni-doh")
                    addProperty("server", "1.1.1.1")
                    addProperty("path", "/dns-query")
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", "cloudflare-dns.com")
                    })
                    protectPath?.let { addProperty("protect_path", it) }
                })
                add(JsonObject().apply {
                    addProperty("type", "https")
                    addProperty("tag", "omni-doh-google")
                    addProperty("server", "8.8.8.8")
                    addProperty("path", "/dns-query")
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", "dns.google")
                    })
                    protectPath?.let { addProperty("protect_path", it) }
                })
            })
            addProperty("final", "omni-doh")
            addProperty("strategy", "prefer_ipv4")
        })
        root.add("route", JsonObject().apply {
            addProperty("final", OUT_TAG)
            addProperty("default_domain_resolver", "omni-doh")
        })
        return root.toString()
    }

    private fun tlsObject(defaultAlpn: List<String>?): JsonObject = JsonObject().apply {
        addProperty("enabled", true)
        addProperty("server_name", profile.sni?.takeIf { it.isNotBlank() } ?: profile.server.orEmpty())
        val alpn = profile.alpn?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: defaultAlpn
        alpn?.let { values -> add("alpn", JsonArray().apply { values.forEach { add(it) } }) }
        addProperty("insecure", profile.insecure == true)
    }

    private fun anyTlsOutbound(protectPath: String?): JsonObject = JsonObject().apply {
        addProperty("type", "anytls")
        addProperty("tag", OUT_TAG)
        addProperty("server", profile.server.orEmpty())
        addProperty("server_port", profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT)
        addProperty("password", profile.password.orEmpty())
        add("tls", tlsObject(null))
        protectPath?.let { addProperty("protect_path", it) }
    }

    private fun trustTunnelOutbound(protectPath: String?): JsonObject {
        val params = paramsObject(profile.trusttunnelParameters)
        return JsonObject().apply {
            addProperty("type", "trusttunnel")
            addProperty("tag", OUT_TAG)
            addProperty("server", profile.server.orEmpty())
            addProperty("server_port", profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT)
            addProperty("username", profile.username.orEmpty())
            addProperty("password", profile.password.orEmpty())
            params.bool("quic")?.let { addProperty("quic", it) }
            params.string("quic_congestion_control")?.let { addProperty("quic_congestion_control", it) }
            params.bool("health_check")?.let { addProperty("health_check", it) }
            add("tls", tlsObject(null))
            protectPath?.let { addProperty("protect_path", it) }
        }
    }

    private fun wireguardEndpoint(protectPath: String?): JsonObject {
        val params = paramsObject(profile.wireguardParameters)
        return JsonObject().apply {
            addProperty("type", "wireguard")
            addProperty("tag", OUT_TAG)
            // Userspace netstack endpoint, never a system interface: the app
            // owns the TUN, this endpoint only carries the SOCKS traffic.
            addProperty("system", false)
            addProperty("mtu", profile.mtu ?: 1280)
            add("address", JsonArray().apply { addressesOf(profile.localAddress).forEach { add(it) } })
            addProperty("private_key", profile.secretKey.orEmpty())
            add("peers", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("address", profile.server.orEmpty())
                    addProperty("port", profile.serverPort?.toIntOrNull() ?: 51820)
                    addProperty("public_key", profile.publicKey.orEmpty())
                    profile.preSharedKey?.takeIf { it.isNotBlank() }?.let { addProperty("pre_shared_key", it) }
                    // ::/0 with no IPv6 interface address makes the endpoint
                    // reject/stall IPv6 dials; only claim the families the
                    // profile actually has an address for.
                    val local = addressesOf(profile.localAddress)
                    add("allowed_ips", JsonArray().apply {
                        add("0.0.0.0/0")
                        if (local.any { it.contains(':') }) add("::/0")
                    })
                    val reserved = profile.reserved.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }
                    if (reserved.size == 3 && reserved.any { it != 0 }) {
                        add("reserved", JsonArray().apply { reserved.forEach { add(it) } })
                    }
                    // PersistentKeepalive defaults to 25 when the profile
                    // names none: on mobile NAT the UDP mapping dies
                    // without it and the handshake stalls until the probe
                    // gives up. A profile may carry its own value.
                    val keepalive = params.get("persistent_keepalive_interval")
                    if (keepalive != null) add("persistent_keepalive_interval", keepalive.deepCopy())
                    else addProperty("persistent_keepalive_interval", 25)
                })
            })
            protectPath?.let { addProperty("protect_path", it) }
        }
    }

    /**
     * VLESS over XHTTP+REALITY on sing-box-lx: a `vless` outbound whose transport is the
     * `with_xhttp` XHTTP client and whose TLS block carries REALITY plus the uTLS fingerprint
     * REALITY needs. The profile's Xray-shaped `extra` JSON is translated key by key to the
     * snake_case fields sing-box-lx accepts; unknown keys are dropped rather than passed
     * through to a parser that would refuse the whole config.
     */
    private fun vlessXhttpRealityOutbound(protectPath: String?): JsonObject = JsonObject().apply {
        addProperty("type", "vless")
        addProperty("tag", OUT_TAG)
        addProperty("server", profile.server.orEmpty())
        addProperty("server_port", profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT)
        addProperty("uuid", profile.password.orEmpty())
        profile.flow?.takeIf { it.isNotBlank() }?.let { addProperty("flow", it) }
        profile.method?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
            ?.let { addProperty("encryption", it) }
        add("tls", JsonObject().apply {
            addProperty("enabled", true)
            addProperty(
                "server_name",
                profile.sni?.takeIf { it.isNotBlank() }
                    ?: profile.host?.takeIf { it.isNotBlank() }
                    ?: profile.server.orEmpty(),
            )
            profile.alpn?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?.let { values -> add("alpn", JsonArray().apply { values.forEach { add(it) } }) }
            add("utls", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("fingerprint", profile.fingerPrint?.takeIf { it.isNotBlank() } ?: "chrome")
            })
            add("reality", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("public_key", profile.publicKey.orEmpty())
                profile.shortId?.takeIf { it.isNotBlank() }?.let { addProperty("short_id", it) }
            })
        })
        add("transport", xhttpTransport())
        protectPath?.let { addProperty("protect_path", it) }
    }

    /** The XHTTP transport object: host/path/mode from the profile, the rest from `extra`. */
    private fun xhttpTransport(): JsonObject {
        val transport = JsonObject()
        transport.addProperty("type", "xhttp")
        profile.host?.takeIf { it.isNotBlank() }?.let { transport.addProperty("host", it) }
        transport.addProperty("path", profile.path?.takeIf { it.isNotBlank() } ?: "/")
        profile.xhttpMode?.takeIf { it.isNotBlank() }?.let { transport.addProperty("mode", it) }
        val extra = paramsObject(profile.xhttpExtra)
        XHTTP_EXTRA_KEYS.forEach { (xrayKey, singBoxKey) ->
            val value = extra.get(xrayKey) ?: extra.get(singBoxKey) ?: return@forEach
            if (singBoxKey == "xmux" && value.isJsonObject) {
                val xmux = JsonObject()
                XMUX_KEYS.forEach { (xrayXmuxKey, singBoxXmuxKey) ->
                    val xmuxValue = value.asJsonObject.get(xrayXmuxKey)
                        ?: value.asJsonObject.get(singBoxXmuxKey)
                    xmuxValue?.let { xmux.add(singBoxXmuxKey, it.deepCopy()) }
                }
                if (xmux.size() > 0) transport.add("xmux", xmux)
            } else {
                transport.add(singBoxKey, value.deepCopy())
            }
        }
        return transport
    }

    private fun tuicOutbound(protectPath: String?): JsonObject {
        val params = paramsObject(profile.tuicParameters)
        return JsonObject().apply {
            addProperty("type", "tuic")
            addProperty("tag", OUT_TAG)
            addProperty("server", profile.server.orEmpty())
            addProperty("server_port", profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT)
            addProperty("uuid", profile.username.orEmpty())
            addProperty("password", profile.password.orEmpty())
            addProperty("congestion_control", params.string("congestion_control") ?: "bbr")
            addProperty("udp_relay_mode", params.string("udp_relay_mode") ?: "native")
            addProperty("zero_rtt_handshake", params.bool("zero_rtt_handshake") ?: true)
            add("tls", JsonObject().apply {
                addProperty("enabled", true)
                addProperty("server_name", profile.sni?.takeIf { it.isNotBlank() } ?: profile.server.orEmpty())
                add("alpn", JsonArray().apply {
                    (profile.alpn?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listOf("h3"))
                        .forEach { add(it) }
                })
                addProperty("insecure", profile.insecure == true)
            })
            protectPath?.let { addProperty("protect_path", it) }
        }
    }

    // ── sing-box as the chosen core for the protocols both cores speak ─────────────────────────

    /**
     * A sing-box outbound for VMess, VLESS, Trojan, Shadowsocks, SOCKS, HTTP or
     * Hysteria2, built from the same profile fields Xray reads. Transports are
     * tcp, ws, grpc, http (h2), httpupgrade and xhttp; security is none, TLS or
     * REALITY (with the uTLS fingerprint REALITY needs), so a profile can move
     * between Xray and sing-box by the engine choice alone.
     */
    private fun singBoxProtocolOutbound(protectPath: String?): JsonObject = JsonObject().apply {
        val type = when (profile.configType) {
            EConfigType.VMESS -> "vmess"
            EConfigType.VLESS -> "vless"
            EConfigType.TROJAN -> "trojan"
            EConfigType.SHADOWSOCKS -> "shadowsocks"
            EConfigType.SOCKS -> "socks"
            EConfigType.HTTP -> "http"
            EConfigType.HYSTERIA2 -> "hysteria2"
            else -> error("sing-box cannot dial ${profile.configType}")
        }
        addProperty("type", type)
        addProperty("tag", OUT_TAG)
        addProperty("server", profile.server.orEmpty())
        addProperty("server_port", profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT)
        when (profile.configType) {
            EConfigType.VMESS -> {
                addProperty("uuid", profile.password.orEmpty())
                addProperty("security", profile.method?.takeIf { it.isNotBlank() } ?: "auto")
                addProperty("alter_id", 0)
            }
            EConfigType.VLESS -> {
                addProperty("uuid", profile.password.orEmpty())
                profile.flow?.takeIf { it.isNotBlank() }?.let { addProperty("flow", it) }
                profile.method?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
                    ?.let { addProperty("encryption", it) }
            }
            EConfigType.TROJAN -> addProperty("password", profile.password.orEmpty())
            EConfigType.SHADOWSOCKS -> {
                addProperty("method", profile.method?.takeIf { it.isNotBlank() } ?: "aes-256-gcm")
                addProperty("password", profile.password.orEmpty())
                profile.obfs?.takeIf { it.isNotBlank() }?.let { plugin ->
                    addProperty("plugin", plugin)
                    profile.obfsPassword?.takeIf { it.isNotBlank() }
                        ?.let { addProperty("plugin_opts", it) }
                }
            }
            EConfigType.SOCKS -> {
                addProperty("version", "5")
                profile.username?.takeIf { it.isNotBlank() }?.let { addProperty("username", it) }
                profile.password?.takeIf { it.isNotBlank() }?.let { addProperty("password", it) }
            }
            EConfigType.HTTP -> {
                profile.username?.takeIf { it.isNotBlank() }?.let { addProperty("username", it) }
                profile.password?.takeIf { it.isNotBlank() }?.let { addProperty("password", it) }
                profile.path?.takeIf { it.isNotBlank() && it != "/" }?.let { addProperty("path", it) }
            }
            EConfigType.HYSTERIA2 -> {
                addProperty("password", profile.password.orEmpty())
                profile.bandwidthUp?.toIntOrNull()?.let { addProperty("up_mbps", it) }
                profile.bandwidthDown?.toIntOrNull()?.let { addProperty("down_mbps", it) }
                profile.obfsPassword?.takeIf { it.isNotBlank() }?.let { obfsPassword ->
                    add("obfs", JsonObject().apply {
                        addProperty("type", profile.obfs?.takeIf { it.isNotBlank() } ?: "salamander")
                        addProperty("password", obfsPassword)
                    })
                }
                profile.portHopping?.takeIf { it.isNotBlank() }?.let { hopping ->
                    add("server_ports", JsonArray().apply {
                        hopping.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            .forEach { add(it.replace('-', ':')) }
                    })
                    profile.portHoppingInterval?.toIntOrNull()?.let {
                        addProperty("hop_interval", "${it}s")
                    }
                }
            }
            else -> {}
        }
        if (profile.configType in setOf(EConfigType.VMESS, EConfigType.VLESS, EConfigType.TROJAN)) {
            transportObject()?.let { add("transport", it) }
        }
        tlsBlock()?.let { add("tls", it) }
        protectPath?.let { addProperty("protect_path", it) }
    }

    /** The V2Ray transport object for the profile's network, or null for plain TCP. */
    private fun transportObject(): JsonObject? {
        return when (profile.network?.trim()?.lowercase()) {
            null, "", "tcp", "raw" -> null
            "ws", "websocket" -> JsonObject().apply {
                addProperty("type", "ws")
                addProperty("path", profile.path?.takeIf { it.isNotBlank() } ?: "/")
                profile.host?.takeIf { it.isNotBlank() }?.let { host ->
                    add("headers", JsonObject().apply { addProperty("Host", host) })
                }
            }
            "grpc" -> JsonObject().apply {
                addProperty("type", "grpc")
                profile.serviceName?.takeIf { it.isNotBlank() }
                    ?.let { addProperty("service_name", it) }
            }
            "h2", "http" -> JsonObject().apply {
                addProperty("type", "http")
                addProperty("path", profile.path?.takeIf { it.isNotBlank() } ?: "/")
                profile.host?.takeIf { it.isNotBlank() }?.let { host ->
                    add("host", JsonArray().apply {
                        host.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            .forEach { add(it) }
                    })
                }
            }
            "httpupgrade" -> JsonObject().apply {
                addProperty("type", "httpupgrade")
                addProperty("path", profile.path?.takeIf { it.isNotBlank() } ?: "/")
                profile.host?.takeIf { it.isNotBlank() }?.let { addProperty("host", it) }
            }
            "xhttp", "splithttp" -> xhttpTransport()
            else -> null
        }
    }

    /** TLS or REALITY as the profile asks, or null when the profile is plain. */
    private fun tlsBlock(): JsonObject? {
        val security = profile.security?.trim()?.lowercase()
        val needsTls = security == AppConfig.TLS || security == AppConfig.REALITY ||
            profile.configType == EConfigType.HYSTERIA2
        if (!needsTls) return null
        return JsonObject().apply {
            addProperty("enabled", true)
            addProperty(
                "server_name",
                profile.sni?.takeIf { it.isNotBlank() }
                    ?: profile.host?.takeIf { it.isNotBlank() }?.substringBefore(',')
                    ?: profile.server.orEmpty(),
            )
            profile.alpn?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?.let { values -> add("alpn", JsonArray().apply { values.forEach { add(it) } }) }
            if (security == AppConfig.REALITY) {
                add("utls", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty(
                        "fingerprint",
                        profile.fingerPrint?.takeIf { it.isNotBlank() } ?: "chrome",
                    )
                })
                add("reality", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty("public_key", profile.publicKey.orEmpty())
                    profile.shortId?.takeIf { it.isNotBlank() }
                        ?.let { addProperty("short_id", it) }
                })
            } else {
                addProperty("insecure", profile.insecure == true)
                profile.fingerPrint?.takeIf { it.isNotBlank() }?.let { fingerprint ->
                    add("utls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("fingerprint", fingerprint)
                    })
                }
            }
        }
    }

    // ── ByeDPI (ciadpi: a local desync SOCKS proxy, no server, no root) ───────────────────────

    /**
     * The validated ciadpi arguments from the profile. Only desync options are
     * allowed through; listen address/port, daemon and transparent mode are
     * the app's to set, never the profile's.
     */
    fun byedpiArgs(): List<String> = parseByedpiArgs(profile.engineParameters)

    // ── Geph (the official geph5 client; a free Geph account is required) ─────────────────────

    private fun gephConfig(): String {
        val params = paramsObject(profile.engineParameters)
        val sb = StringBuilder()
        // geph5's Config is deny_unknown_fields and every field without a
        // serde default must be present, even as null. The missing
        // pac_listen made geph5-client die on config parse before opening
        // any port — the 1.0.6 "Native proxy client stopped" for Geph.
        // control_listen stays null: the control protocol is
        // unauthenticated, so a TCP listener would let any app on the phone
        // drive the tunnel; nothing here needs it.
        sb.append("socks5_listen: ").append(yamlQuote("${AppConfig.LOOPBACK}:$port")).append('\n')
        sb.append("http_proxy_listen: ").append(yamlQuote("${AppConfig.LOOPBACK}:${port + 2}")).append('\n')
        sb.append("pac_listen: null\n")
        sb.append("control_listen: null\n")
        sb.append("allow_lan: false\n")
        val exit = params.string("exit") ?: "auto"
        if (exit == "auto") {
            sb.append("exit_constraint: auto\n")
        } else {
            sb.append("exit_constraint:\n  country: ").append(yamlQuote(exit.uppercase())).append('\n')
        }
        sb.append("allow_direct: false\n")
        // The account code is normalised defensively here too: a profile
        // saved before the secret field existed, or pasted with spaces,
        // dashes or Persian/Arabic digits, must still reach Geph as the
        // plain digit string the broker expects.
        val secret = stripGephSecret(params.string("secret"))
        // Per-account cache at a stable absolute path under filesDir: the
        // cache holds the account's auth token, so two accounts must never
        // share one file, and a bare relative name landed wherever the
        // session's working directory happened to be — a fresh cache (and
        // a fresh broker auth) on every start.
        val accountKey = secret?.takeIf { it.isNotBlank() }
            ?: profile.username.orEmpty()
        sb.append("cache: ").append(yamlQuote(gephCachePath(accountKey))).append('\n')
        // The broker sources and keys are Geph's own published defaults, the
        // same ones its official client ships; the account is the user's.
        sb.append(GEPH_BROKER_YAML)
        if (!secret.isNullOrBlank()) {
            sb.append("credentials:\n  secret: ").append(yamlQuote(secret)).append('\n')
        } else {
            sb.append("credentials:\n  legacy_username_password:\n")
            sb.append("    username: ").append(yamlQuote(profile.username.orEmpty())).append('\n')
            sb.append("    password: ").append(yamlQuote(profile.password.orEmpty())).append('\n')
        }
        return sb.toString()
    }


    /**
     * The stable absolute Geph cache path for [accountKey]: one file per
     * account under `filesDir/geph/`, created up front so the client never
     * dies on a missing parent directory. Falls back to the bare file name
     * only where no application context exists (unit tests).
     */
    private fun gephCachePath(accountKey: String): String {
        val cacheName = "geph-cache-" +
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(accountKey.toByteArray(Charsets.UTF_8))
                .take(8).joinToString("") { "%02x".format(it) } + ".db"
        val filesDir = runCatching {
            com.v2ray.ang.AngApplication.application.filesDir
        }.getOrNull() ?: return cacheName
        val directory = java.io.File(filesDir, "geph")
        runCatching { directory.mkdirs() }
        return java.io.File(directory, cacheName).absolutePath
    }

    // ── Lantern (the official radiance backend; Lantern brings its servers) ────────────────────

    private fun lanternConfig(): String {
        val params = paramsObject(profile.engineParameters)
        return buildString {
            append("socks=").append(AppConfig.LOOPBACK).append(':').append(port).append('\n')
            params.string("country")?.let { append("country=").append(it).append('\n') }
        }
    }

    private fun naiveConfig(bridgePort: Int): String {
        val host = profile.sni?.takeIf { it.isNotBlank() } ?: profile.server.orEmpty()
        val proxyHost = if (':' in host) "[$host]" else host
        val user = java.net.URLEncoder.encode(profile.username.orEmpty(), "UTF-8").replace("+", "%20")
        val pass = java.net.URLEncoder.encode(profile.password.orEmpty(), "UTF-8").replace("+", "%20")
        return JsonObject().apply {
            addProperty("listen", "socks://127.0.0.1:$port")
            addProperty("proxy", "https://$user:$pass@$proxyHost:${profile.serverPort}")
            // TLS and HTTP/2 remain end-to-end in official Chromium NaiveProxy. Only its TCP
            // connection to the server goes through our protected opaque byte relay.
            addProperty("host-resolver-rules", "MAP $host 127.0.0.1:$bridgePort")
        }.toString()
    }

    // ── ShadowQUIC (gaming baseline) ────────────────────────────────────────────────────────────

    private fun shadowQuicConfig(protectPath: String?): String {
        val params = paramsObject(profile.shadowquicParameters)
        val server = profile.server.orEmpty()
        val serverPort = profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT
        val alpn = profile.alpn?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listOf("h3")
        val sb = StringBuilder()
        sb.append("inbounds:\n")
        sb.append("  - tag: ").append(IN_TAG).append('\n')
        sb.append("    type: socks\n")
        sb.append("    bind-addr: ").append(yamlQuote("${AppConfig.LOOPBACK}:$port")).append('\n')
        sb.append("outbounds:\n")
        sb.append("  - tag: ").append(OUT_TAG).append('\n')
        sb.append("    type: shadowquic\n")
        sb.append("    addr: ").append(yamlQuote("$server:$serverPort")).append('\n')
        sb.append("    username: ").append(yamlQuote(profile.username.orEmpty())).append('\n')
        sb.append("    password: ").append(yamlQuote(profile.password.orEmpty())).append('\n')
        sb.append("    server-name: ").append(yamlQuote(profile.sni?.takeIf { it.isNotBlank() } ?: server)).append('\n')
        sb.append("    alpn: [").append(alpn.joinToString(", ") { yamlQuote(it) }).append("]\n")
        sb.append("    congestion-control: ").append(params.string("congestion_control") ?: "bbr").append('\n')
        sb.append("    zero-rtt: ").append(params.bool("zero_rtt") ?: true).append('\n')
        sb.append("    over-stream: ").append(params.bool("over_stream") ?: false).append('\n')
        sb.append("    initial-mtu: ").append(params.int("initial_mtu") ?: 1300).append('\n')
        sb.append("    min-mtu: ").append(params.int("min_mtu") ?: 1200).append('\n')
        sb.append("    mtu-discovery: ").append(params.bool("mtu_discovery") ?: true).append('\n')
        sb.append("    blackhole-detection: ").append(params.bool("blackhole_detection") ?: false).append('\n')
        sb.append("    keep-alive-interval: ").append(params.int("keep_alive_interval") ?: 10000).append('\n')
        sb.append("    gso: ").append(params.bool("gso") ?: true).append('\n')
        protectPath?.let { sb.append("    protect-path: ").append(yamlQuote(it)).append('\n') }
        sb.append("router:\n")
        sb.append("  default-outbound: ").append(OUT_TAG).append('\n')
        sb.append("log-level: ").append(yamlQuote("warn")).append('\n')
        return sb.toString()
    }

    companion object {
        /** Above GUTS (18002) so a session of each could coexist; only one QUIC sidecar runs at a time. */
        const val DEFAULT_SOCKS_PORT = 18003
        private const val IN_TAG = "quic-in"
        private const val OUT_TAG = "quic-out"
        private const val REDACTED = "***"

        /**
         * XHTTP `extra` keys as Xray writes them, mapped to the snake_case fields the
         * sing-box-lx XHTTP transport accepts. A profile imported from sing-box already
         * holds the snake_case spelling, so both are read.
         */
        private val XHTTP_EXTRA_KEYS = listOf(
            "headers" to "headers",
            "xPaddingBytes" to "x_padding_bytes",
            "xPaddingObfsMode" to "x_padding_obfs_mode",
            "xPaddingKey" to "x_padding_key",
            "xPaddingHeader" to "x_padding_header",
            "xPaddingPlacement" to "x_padding_placement",
            "xPaddingMethod" to "x_padding_method",
            "uplinkHTTPMethod" to "uplink_http_method",
            "sessionIDPlacement" to "session_placement",
            "sessionIDKey" to "session_key",
            "sessionIDTable" to "session_table",
            "sessionIDLength" to "session_length",
            "seqPlacement" to "seq_placement",
            "seqKey" to "seq_key",
            "uplinkDataPlacement" to "uplink_data_placement",
            "uplinkDataKey" to "uplink_data_key",
            "uplinkChunkSize" to "uplink_chunk_size",
            "scMaxEachPostBytes" to "sc_max_each_post_bytes",
            "scMinPostsIntervalMs" to "sc_min_posts_interval_ms",
            "scMaxConcurrentPosts" to "sc_max_concurrent_posts",
            "scMaxBufferedPosts" to "sc_max_buffered_posts",
            "scStreamUpServerSecs" to "sc_stream_up_server_secs",
            "serverMaxHeaderBytes" to "server_max_header_bytes",
            "noSSEHeader" to "no_sse_header",
            "noGRPCHeader" to "no_grpc_header",
            "xmux" to "xmux",
        )

        /** XMUX sub-keys, Xray spelling to sing-box-lx spelling. */
        private val XMUX_KEYS = listOf(
            "maxConcurrency" to "max_concurrency",
            "maxConnections" to "max_connections",
            "cMaxReuseTimes" to "c_max_reuse_times",
            "hMaxRequestTimes" to "h_max_request_times",
            "hMaxReusableSecs" to "h_max_reusable_secs",
            "hKeepAlivePeriod" to "h_keep_alive_period",
        )

        /**
         * Geph's own published broker sources and keys, copied from the
         * official client's default config; the account stays the user's.
         */
        private val GEPH_BROKER_YAML = """
            broker:
              priority_race:
                1500:
                  aws_lambda:
                    function_name: geph-lambda-bouncer
                    region: us-east-1
                    obfs_key: "855MJGAMB58MCPJBB97NADJ36D64WM2T:C4TN2M1H68VNMRVCCH57GDV2C5VN6V3RB8QMWP235D0P4RT2ACV7GVTRCHX3EC37"
                1000:
                  fronted:
                    front: https://gcore.com/
                    host: broker-gcore.geph.io
                0:
                  fronted:
                    front: https://fonts.bunny.net/
                    host: geph-broker-d5ff98b7.b-cdn.net
                500:
                  fronted:
                    front: https://www.cdn77.com/
                    host: 1826209743.rsc.cdn77.org
            tunneled_broker:
              direct: https://broker.geph.io
            broker_keys:
              master: 88c1d2d4197bed815b01a22cadfc6c35aa246dddb553682037a118aebfaa3954
              mizaru_free: 0558216cbab7a9c46f298f4c26e171add9af87d0694988b8a8fe52ee932aa754
              mizaru_plus: cf6f58868c6d9459b3a63bc2bd86165631b3e916bad7f62b578cd9614e0bcb3b
              mizaru_bw: 3082010a0282010100d0ae53a794ea37bf2e100cb3a872177ec6c11e8375fdcbf92960ce0293465674eb1426a1841b7622a58979a5ff3f8aa2301a621545e9b90bb39d1a6bfda19d6ca1aae74a3192ddfd2b9558eb652c3c2c22f42bdde272852fb67d93cae5846213512c474bf799844aee019bf718f6fa64223be06364459fc8dec66796b141d450d730c4fffe1cac7df8f05591560afa44bcf274f6c0e2303b39c21ab09d19b459ee594512b8341f3d407c026e2509f42c6d89f82f6a3a36fd5c05ad423cd99ad39089403eb9122ea60ef6648afff65438e8e26ce41fa55b9b18741965c77a627bae947bd38fc345e9adab42d6c458f6e194e4232cfd3f04924d5a5e932fe769610203010001
            port_forward: []
            spoof_dns: false
            passthrough_china: false
            dry_run: false
            sess_metadata: {}
            task_limit: null
            """.trimIndent() + "\n"

        /** Protocols sing-box can dial beside Xray, so the engine choice applies to them. */
        val SINGBOX_CAPABLE = setOf(
            EConfigType.VMESS, EConfigType.VLESS, EConfigType.TROJAN,
            EConfigType.SHADOWSOCKS, EConfigType.SOCKS, EConfigType.HTTP,
            EConfigType.HYSTERIA2, EConfigType.WIREGUARD,
        )

        /** ciadpi options a profile may set; listen/daemon/transparent stay the app's. */
        private val BYEDPI_FLAGS_WITH_VALUE = setOf(
            "--fake", "--ttl", "--fake-sni", "--fake-tls-mod", "--md5sig", "--disorder",
            "--split", "--tlsrec", "--oob", "--oob-data", "--http", "--udp-fake",
            "--udp-len", "--def-ttl", "--min-ttl", "--max-ttl", "--drop-sack",
            "--tfo", "--auto", "--timeout", "--conn-ip", "--buf-size", "--max-conn",
            "--hosts", "--pf", "--proto", "--ipset",
            // Documented in the official byedpi README; dropping them made
            // valid user strategies silently weaker than written.
            "--auto-mode", "--cache-ttl", "--disoob", "--fake-offset",
            "--fake-data", "--round", "--mod-http", "--tls-sni", "--tlsver",
        )
        private val BYEDPI_FLAGS_BARE = setOf(
            "--fake", "--disorder", "--split", "--tlsrec", "--oob", "--md5sig",
            "--drop-sack", "--tfo", "--no-udp", "--no-domain", "--disoob",
        )


        /**
         * The plain digit string of a Geph account code as the user may
         * paste it: spaces and dashes removed, Persian (۰-۹) and
         * Arabic-Indic (٠-٩) digits folded to ASCII. Null when nothing
         * digit-like remains. Length is not judged here; see
         * [normalizeGephSecret].
         */
        internal fun stripGephSecret(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val digits = StringBuilder()
            for (char in raw) {
                when {
                    char in '0'..'9' -> digits.append(char)
                    char in '\u06F0'..'\u06F9' -> digits.append('0' + (char - '\u06F0'))
                    char in '\u0660'..'\u0669' -> digits.append('0' + (char - '\u0660'))
                    char == ' ' || char == '-' || char == '\t' || char == '\u00A0' -> Unit
                    else -> return null
                }
            }
            return digits.toString().takeIf { it.isNotEmpty() }
        }

        /**
         * A Geph account code (secret) ready to store and send, or null
         * when [raw] is not one: after [stripGephSecret] it must be
         * 16 to 40 digits. The username/password route is closed
         * server-side for accounts that have a secret, so this code is
         * the primary credential, not an alternative spelling of one.
         */
        fun normalizeGephSecret(raw: String?): String? =
            stripGephSecret(raw)?.takeIf { it.length in 16..40 }

        /**
         * Parses a ByeDPI argument string into validated ciadpi arguments.
         * Unknown or app-owned options are dropped, never passed through.
         */
        fun parseByedpiArgs(raw: String?): List<String> {
            val tokens = raw.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val out = ArrayList<String>()
            var i = 0
            while (i < tokens.size) {
                val token = tokens[i]
                val name = token.substringBefore('=')
                val inlineValue = token.substringAfter('=', "")
                when {
                    name in BYEDPI_FLAGS_WITH_VALUE && inlineValue.isNotEmpty() -> {
                        out += "$name=$inlineValue"; i++
                    }
                    name in BYEDPI_FLAGS_WITH_VALUE && i + 1 < tokens.size &&
                        !tokens[i + 1].startsWith("--") -> {
                        out += name; out += tokens[i + 1]; i += 2
                    }
                    name in BYEDPI_FLAGS_BARE -> { out += name; i++ }
                    // Short desync flags ciadpi documents (-s, -d, -f, -t, -r, -o, -a, -A, -K, -n, -e, -q).
                    Regex("^-[sdftr oaAKneq].*").matches(token) && !token.startsWith("--") -> {
                        out += token; i++
                    }
                    else -> i++
                }
            }
            return out
        }

        /** The XHTTP modes both Xray and sing-box-lx accept. */
        val XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")

        /** The engine a protocol rides, or null when the protocol is not a QUIC sidecar. */
        fun engineOf(type: EConfigType): Engine? = when (type) {
            EConfigType.TUIC, EConfigType.ANYTLS, EConfigType.TRUSTTUNNEL,
            EConfigType.OPENVPN -> Engine.SING_BOX
            EConfigType.NAIVE -> Engine.NAIVE
            EConfigType.SHADOWQUIC -> Engine.SHADOW_QUIC
            EConfigType.BYEDPI -> Engine.BYEDPI
            EConfigType.GEPH -> Engine.GEPH
            EConfigType.LANTERN -> Engine.LANTERN
            else -> null
        }

        fun isQuicType(type: EConfigType): Boolean = engineOf(type) != null

        /**
         * VLESS over XHTTP+REALITY rides the sing-box sidecar instead of Xray: the
         * sing-box-lx build carries the XHTTP transport (`with_xhttp`) and the REALITY
         * handshake, so this one combination is dialled by sing-box and Xray only dials
         * its loopback SOCKS listener, exactly as for the QUIC family. Every other
         * VLESS profile stays on Xray.
         */
        fun isVlessXhttpReality(profile: ProfileItem): Boolean =
            profile.configType == EConfigType.VLESS &&
                profile.network?.trim().equals("xhttp", ignoreCase = true) &&
                profile.security?.trim().equals(AppConfig.REALITY, ignoreCase = true)

        /**
         * Whether sing-box dials [profile]: the user chose it for a protocol
         * both cores speak, or the combination is one only sing-box speaks
         * (VLESS over XHTTP+REALITY, XHTTP with REALITY on any of VMess/
         * VLESS/Trojan). An explicit Xray choice wins over the automatic rule
         * only where Xray can actually dial the combination.
         */
        fun usesSingBox(profile: ProfileItem): Boolean {
            if (profile.configType !in SINGBOX_CAPABLE) return false
            val choice = profile.coreEngine?.trim()?.lowercase()
            if (choice == "singbox" || choice == "sing-box") return true
            val xhttpReality = profile.network?.trim().equals("xhttp", ignoreCase = true) &&
                profile.security?.trim().equals(AppConfig.REALITY, ignoreCase = true) &&
                profile.configType in setOf(EConfigType.VMESS, EConfigType.VLESS, EConfigType.TROJAN)
            if (choice == "xray") return xhttpReality && profile.configType == EConfigType.VLESS
            return xhttpReality
        }

        /** Whether [profile] needs a sidecar session at all, by type or by combination. */
        fun usesSidecar(profile: ProfileItem): Boolean =
            isQuicType(profile.configType) || usesSingBox(profile)

        /** The engine [profile] rides, or null when Xray dials it directly. */
        fun engineOf(profile: ProfileItem): Engine? =
            if (usesSingBox(profile)) {
                Engine.SING_BOX
            } else {
                engineOf(profile.configType)
            }

        /** @return null when [profile] can start a session, else the first problem found. */
        fun normalize(profile: ProfileItem): Problem? {
            val engine = engineOf(profile) ?: return Problem.PARAMS_INVALID
            // Engines that bring their own servers (Lantern, Geph) or work
            // without one (ByeDPI) have no server/port to validate.
            val serverless = profile.configType in setOf(
                EConfigType.BYEDPI, EConfigType.GEPH, EConfigType.LANTERN,
            )
            if (!serverless) {
                if (profile.server.isNullOrBlank()) return Problem.SERVER_MISSING
                val port = profile.serverPort?.toIntOrNull()
                if (port == null || port !in 1..65535) return Problem.PORT_INVALID
            }
            if (engine == Engine.NAIVE) {
                if (profile.insecure == true) return Problem.PARAMS_INVALID
                val host = profile.sni?.takeIf { it.isNotBlank() } ?: profile.server.orEmpty()
                if (host.any { it.isWhitespace() || it in ",/\\@?#" }) return Problem.PARAMS_INVALID
            }
            when (profile.configType) {
                EConfigType.TUIC, EConfigType.SHADOWQUIC, EConfigType.NAIVE,
                EConfigType.TRUSTTUNNEL -> {
                    if (profile.username.isNullOrBlank() || profile.password.isNullOrBlank()) return Problem.CREDENTIALS_MISSING
                }
                EConfigType.ANYTLS, EConfigType.TROJAN, EConfigType.SHADOWSOCKS,
                EConfigType.HYSTERIA2 -> {
                    if (profile.password.isNullOrBlank()) return Problem.CREDENTIALS_MISSING
                }
                EConfigType.WIREGUARD -> {
                    if (profile.secretKey.isNullOrBlank() || profile.publicKey.isNullOrBlank()) return Problem.KEYS_MISSING
                    if (addressesOf(profile.localAddress).isEmpty()) return Problem.ADDRESS_MISSING
                }
                EConfigType.VMESS, EConfigType.VLESS -> {
                    if (profile.password.isNullOrBlank()) return Problem.CREDENTIALS_MISSING
                    if (profile.security?.trim().equals(AppConfig.REALITY, ignoreCase = true) &&
                        profile.publicKey.isNullOrBlank()
                    ) return Problem.KEYS_MISSING
                    val mode = profile.xhttpMode?.trim()?.lowercase()
                    if (!mode.isNullOrEmpty() && mode !in XHTTP_MODES) return Problem.PARAMS_INVALID
                }
                EConfigType.GEPH -> {
                    val secret = normalizeGephSecret(
                        paramsObject(profile.engineParameters).string("secret"),
                    )
                    if (secret == null &&
                        (profile.username.isNullOrBlank() || profile.password.isNullOrBlank())
                    ) return Problem.CREDENTIALS_MISSING
                }
                EConfigType.OPENVPN -> {
                    val text = profile.openvpnConfig
                    if (text.isNullOrBlank() ||
                        com.v2ray.ang.fmt.OpenVpnFmt.endpoint(profile, OUT_TAG, null) == null
                    ) return Problem.PARAMS_INVALID
                }
                EConfigType.BYEDPI -> {
                    if (parseByedpiArgs(profile.engineParameters).isEmpty() &&
                        !profile.engineParameters.isNullOrBlank()
                    ) return Problem.PARAMS_INVALID
                }
                else -> {}
            }
            // Reject malformed advanced-parameter JSON early rather than at core start.
            val raw = when (profile.configType) {
                EConfigType.SHADOWQUIC -> profile.shadowquicParameters
                EConfigType.TUIC -> profile.tuicParameters
                EConfigType.WIREGUARD -> profile.wireguardParameters
                EConfigType.TRUSTTUNNEL -> profile.trusttunnelParameters
                EConfigType.VLESS, EConfigType.VMESS, EConfigType.TROJAN -> profile.xhttpExtra
                EConfigType.GEPH, EConfigType.LANTERN -> profile.engineParameters
                else -> null
            }
            if (!raw.isNullOrBlank() && runCatching { JsonParser.parseString(raw).asJsonObject }.isFailure) {
                return Problem.PARAMS_INVALID
            }
            return null
        }

        fun of(profile: ProfileItem, listenPort: Int = DEFAULT_SOCKS_PORT): QuicCore {
            require(normalize(profile) == null) { "Invalid QUIC sidecar profile" }
            return QuicCore(engineOf(profile)!!, listenPort, profile.copy())
        }

        /** Local addresses as sing-box prefixes; a bare IPv4 gets /32 and a bare IPv6 gets /128. */
        internal fun addressesOf(text: String?): List<String> =
            text.orEmpty().split(',', ';', '\n', ' ')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { addr ->
                    if (addr.contains('/')) addr
                    else if (addr.contains(':')) "$addr/128"
                    else "$addr/32"
                }

        private fun paramsObject(raw: String?): JsonObject =
            if (raw.isNullOrBlank()) JsonObject()
            else runCatching { JsonParser.parseString(raw).asJsonObject }.getOrDefault(JsonObject())

        /** A double-quoted YAML scalar with the escapes YAML requires. */
        internal fun yamlQuote(value: String): String {
            val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\t", "\\t")
            return "\"$escaped\""
        }
    }
}

private fun JsonObject.string(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }

private fun JsonObject.int(key: String): Int? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt

private fun JsonObject.bool(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
