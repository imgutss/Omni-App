package com.v2ray.ang.fmt

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType

/**
 * Reads an OpenVPN client configuration (`.ovpn`) into an Omni profile and
 * translates it to the sing-box `openvpn-client` endpoint the sidecar dials.
 *
 * The profile keeps the whole `.ovpn` text in [ProfileItem.openvpnConfig];
 * username/password fields override an inline `auth-user-pass`. Only the
 * directives the sing-box endpoint understands are translated — an option it
 * cannot honour (a script hook, a plugin) is dropped, never faked, and the
 * endpoint still has to prove real traffic before anything says connected.
 */
object OpenVpnFmt {

    /** True when [text] reads as an OpenVPN client config rather than a link list. */
    fun looksLikeOpenVpn(text: String): Boolean {
        val trimmed = text.trimStart()
        if (!trimmed.contains("remote ") && !trimmed.contains("<ca>")) return false
        return trimmed.lineSequence().any { line ->
            val directive = line.trim().substringBefore(' ').substringBefore('\t')
            directive == "client" || directive == "dev" || directive == "remote"
        } && (trimmed.contains("<ca>") || trimmed.contains("\nca ") || trimmed.startsWith("ca "))
    }

    /** One profile from `.ovpn` text, or null when it names no remote. */
    fun parse(text: String, remarks: String = "OpenVPN"): ProfileItem? {
        val parsed = parseDirectives(text) ?: return null
        val first = parsed.remotes.firstOrNull() ?: return null
        val config = ProfileItem.create(EConfigType.OPENVPN)
        config.remarks = remarks
        config.server = first.host
        config.serverPort = first.port.toString()
        config.network = first.network
        config.openvpnConfig = text
        parsed.username?.let { config.username = it }
        parsed.password?.let { config.password = it }
        return config
    }

    data class Remote(val host: String, val port: Int, val network: String)

    class Parsed(
        val remotes: List<Remote>,
        val username: String?,
        val password: String?,
        val endpoint: JsonObject,
    )

    /**
     * The sing-box endpoint object for [profile], or null when its stored
     * config cannot be translated (no remote, no CA and no static key).
     * [tag] is the endpoint tag routing points at.
     */
    fun endpoint(profile: ProfileItem, tag: String, protectPath: String?): JsonObject? {
        val text = profile.openvpnConfig?.takeIf { it.isNotBlank() } ?: return null
        val parsed = parseDirectives(text) ?: return null
        val endpoint = parsed.endpoint
        endpoint.addProperty("tag", tag)
        // A full-tunnel profile whose server pushes no default route
        // (SoftEther does not) otherwise leaves the endpoint with only
        // advertised routes and the proof destination unrouted. An
        // explicit route-nopull in the file still wins.
        if (!endpoint.has("redirect_gateway") &&
            endpoint.get("route_no_pull")?.asBoolean != true
        ) {
            endpoint.addProperty("redirect_gateway", true)
        }
        // The editor's credentials win over whatever the file carried inline.
        profile.username?.takeIf { it.isNotBlank() }?.let { endpoint.addProperty("username", it) }
        profile.password?.takeIf { it.isNotBlank() }?.let { endpoint.addProperty("password", it) }
        protectPath?.let { endpoint.addProperty("protect_path", it) }
        return endpoint
    }

    internal fun parseDirectives(text: String): Parsed? {
        val blocks = HashMap<String, String>()
        val directives = ArrayList<List<String>>()
        var blockName: String? = null
        val blockBody = StringBuilder()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (blockName != null) {
                if (line == "</$blockName>") {
                    blocks[blockName] = blockBody.toString().trim()
                    blockName = null
                    blockBody.clear()
                } else {
                    blockBody.append(rawLine).append('\n')
                }
                continue
            }
            if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
            val inline = Regex("^<([a-zA-Z0-9_-]+)>$").matchEntire(line)
            if (inline != null) {
                blockName = inline.groupValues[1].lowercase()
                continue
            }
            directives += splitDirective(line)
        }

        var defaultNetwork = "udp"
        var defaultPort = 1194
        val remotes = ArrayList<Remote>()
        var username: String? = null
        var password: String? = null
        val endpoint = JsonObject()
        endpoint.addProperty("type", "openvpn-client")
        val tls = JsonObject()
        var cipher: String? = null
        var dataCiphers: List<String>? = null
        var auth: String? = null
        var tlsAuthKey: String? = null
        var tlsAuthDirection: String? = null
        var tlsCryptKey: String? = null
        var staticKey: String? = null
        var keyDirection: String? = null
        var tlsCipher: String? = null
        var tlsCipherSuites: String? = null
        var explicitFallback: String? = null
        val pullFilters = JsonArray()
        val routes = JsonArray()
        val redirectFlags = JsonArray()
        val peerFingerprints = JsonArray()

        for (parts in directives) {
            if (parts.isEmpty()) continue
            val name = parts[0].lowercase()
            val args = parts.drop(1)
            when (name) {
                "proto" -> args.firstOrNull()?.let { defaultNetwork = normalizeNetwork(it) }
                "port" -> args.firstOrNull()?.toIntOrNull()?.let { defaultPort = it }
                "remote" -> {
                    val host = args.getOrNull(0) ?: continue
                    val port = args.getOrNull(1)?.toIntOrNull() ?: defaultPort
                    val network = args.getOrNull(2)?.let { normalizeNetwork(it) } ?: defaultNetwork
                    remotes += Remote(host, port, network)
                }
                "remote-random" -> endpoint.addProperty("remote_random", true)
                "auth-user-pass" -> {
                    // Inline credentials live in the <auth-user-pass> block; a file
                    // argument names a file this app does not have, so it is ignored
                    // and the profile's own fields carry the credentials instead.
                    blocks["auth-user-pass"]?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
                        ?.let { lines ->
                            username = lines.getOrNull(0)
                            password = lines.getOrNull(1)
                        }
                }
                "cipher" -> cipher = args.firstOrNull()
                "data-ciphers" -> dataCiphers = args.firstOrNull()?.split(':')?.filter { it.isNotBlank() }
                "data-ciphers-fallback" -> explicitFallback = args.firstOrNull()
                "auth" -> auth = args.firstOrNull()
                "tls-auth" -> {
                    tlsAuthDirection = args.getOrNull(1)
                    tlsAuthKey = blocks["tls-auth"]
                }
                "tls-crypt" -> tlsCryptKey = blocks["tls-crypt"]
                "tls-crypt-v2" -> tlsCryptKey = blocks["tls-crypt-v2"]
                "secret" -> {
                    staticKey = blocks["secret"]
                    keyDirection = args.getOrNull(1)
                }
                "key-direction" -> keyDirection = args.firstOrNull()
                "verify-x509-name" -> {
                    args.getOrNull(0)?.let { tls.addProperty("server_name", it) }
                    args.getOrNull(1)?.let { tls.addProperty("server_name_type", it) }
                }
                "remote-cert-tls" -> args.firstOrNull()?.let { tls.addProperty("remote_certificate_tls", it) }
                "remote-cert-ku" -> tls.add("remote_certificate_ku", JsonArray().apply {
                    args.forEach { add(it) }
                })
                "remote-cert-eku" -> args.firstOrNull()?.let { tls.addProperty("remote_certificate_eku", it) }
                "ns-cert-type" -> args.firstOrNull()?.let { tls.addProperty("ns_certificate_type", it) }
                "tls-version-min" -> args.firstOrNull()?.let { tls.addProperty("version_min", it) }
                "tls-version-max" -> args.firstOrNull()?.let { tls.addProperty("version_max", it) }
                "tls-cipher" -> tlsCipher = args.firstOrNull()
                "tls-ciphersuites" -> tlsCipherSuites = args.firstOrNull()
                "mssfix" -> {
                    // `mssfix 0` disables it in OpenVPN; the endpoint spells
                    // that mss_fix_disabled, and the second argument is the
                    // mode (mtu/fixed). Writing mss_fix=0 was refused.
                    val value = args.firstOrNull()?.toIntOrNull()
                    if (value == 0) endpoint.addProperty("mss_fix_disabled", true)
                    else value?.let { endpoint.addProperty("mss_fix", it) }
                    args.getOrNull(1)?.takeIf { it == "mtu" || it == "fixed" }
                        ?.let { endpoint.addProperty("mss_fix_mode", it) }
                }
                "fragment" -> args.firstOrNull()?.toIntOrNull()?.let { endpoint.addProperty("fragment", it) }
                "tun-mtu" -> args.firstOrNull()?.toIntOrNull()?.let { endpoint.addProperty("mtu", it) }
                "ping" -> args.firstOrNull()?.toIntOrNull()?.let {
                    endpoint.addProperty("ping_interval", "${it}s")
                }
                "ping-restart" -> args.firstOrNull()?.toIntOrNull()?.let {
                    if (it == 0) endpoint.addProperty("ping_restart_disabled", true)
                    else endpoint.addProperty("ping_restart", "${it}s")
                }
                "reneg-sec" -> args.firstOrNull()?.toIntOrNull()?.let {
                    if (it == 0) endpoint.addProperty("renegotiate_disabled", true)
                    else endpoint.addProperty("renegotiate_interval", "${it}s")
                }
                "compress" -> {
                    // The endpoint spells `compress lzo` as the identical
                    // comp-lzo mode, a bare `compress` as the stub framing,
                    // and `compress migrate` as no compression (Throne).
                    when (val mode = args.firstOrNull()?.lowercase()) {
                        null -> endpoint.addProperty("compression", "stub")
                        "lzo" -> endpoint.addProperty("compression_lzo", "yes")
                        "migrate" -> endpoint.addProperty("compression", "none")
                        else -> endpoint.addProperty("compression", mode)
                    }
                }
                "comp-lzo" -> endpoint.addProperty(
                    "compression_lzo",
                    // A bare `comp-lzo` is adaptive in OpenVPN, not "yes".
                    args.firstOrNull()?.lowercase() ?: "adaptive",
                )
                "allow-compression" -> args.firstOrNull()?.let {
                    endpoint.addProperty("allow_compression", it)
                }
                "topology" -> args.firstOrNull()?.let { endpoint.addProperty("topology", it) }
                "explicit-exit-notify" -> endpoint.addProperty(
                    "explicit_exit_notify",
                    args.firstOrNull()?.toIntOrNull() ?: 1,
                )
                // keepalive is ping + ping-restart in one line; dropping it
                // (some providers ship `keepalive 10 30`) left the session with no
                // dead-peer detection of its own.
                "keepalive" -> {
                    args.getOrNull(0)?.toIntOrNull()?.let {
                        endpoint.addProperty("ping_interval", "${it}s")
                    }
                    args.getOrNull(1)?.toIntOrNull()?.let {
                        if (it == 0) endpoint.addProperty("ping_restart_disabled", true)
                        else endpoint.addProperty("ping_restart", "${it}s")
                    }
                }
                "route-nopull" -> endpoint.addProperty("route_no_pull", true)
                "pull-filter" -> {
                    // pull-filter accept|ignore|reject "text"
                    val action = args.getOrNull(0)
                    val text = args.getOrNull(1)
                    if (action != null && text != null) {
                        pullFilters.add(JsonObject().apply {
                            addProperty("action", action)
                            addProperty("text", text)
                        })
                    }
                }
                "redirect-gateway" -> {
                    endpoint.addProperty("redirect_gateway", true)
                    args.forEach { flag ->
                        // Host-route exceptions never apply to a userspace
                        // endpoint; the rest ride as flags.
                        if (flag != "bypass-dhcp" && flag != "bypass-dns" &&
                            !redirectFlags.contains(com.google.gson.JsonPrimitive(flag))
                        ) {
                            redirectFlags.add(flag)
                        }
                    }
                }
                "redirect-private" -> {
                    endpoint.addProperty("redirect_private", true)
                    args.forEach { flag ->
                        if (flag != "bypass-dhcp" && flag != "bypass-dns" &&
                            !redirectFlags.contains(com.google.gson.JsonPrimitive(flag))
                        ) {
                            redirectFlags.add(flag)
                        }
                    }
                }
                "block-ipv6" -> endpoint.addProperty("block_ipv6", true)
                "auth-retry" -> args.firstOrNull()?.let {
                    endpoint.addProperty("auth_retry", it)
                }
                "replay-window" -> {
                    args.getOrNull(0)?.toIntOrNull()?.let {
                        endpoint.addProperty("replay_window", it)
                    }
                    args.getOrNull(1)?.toIntOrNull()?.let {
                        endpoint.addProperty("replay_window_time", "${it}s")
                    }
                }
                "reneg-bytes" -> args.firstOrNull()?.toLongOrNull()?.let {
                    endpoint.addProperty("renegotiate_bytes", it)
                }
                "reneg-pkts" -> args.firstOrNull()?.toLongOrNull()?.let {
                    endpoint.addProperty("renegotiate_packets", it)
                }
                "tls-timeout" -> args.firstOrNull()?.toIntOrNull()?.let {
                    endpoint.addProperty("tls_timeout", "${it}s")
                }
                "hand-window" -> args.firstOrNull()?.toIntOrNull()?.let {
                    endpoint.addProperty("handshake_window", "${it}s")
                }
                "route" -> routePrefix(args)?.let { (prefix, rest) ->
                    if (!routes.contains(com.google.gson.JsonPrimitive(prefix))) {
                        routes.add(prefix)
                    }
                    rest.getOrNull(0)?.takeIf { isIpLiteral(it) && !endpoint.has("route_gateway") }
                        ?.let { endpoint.addProperty("route_gateway", it) }
                    rest.getOrNull(1)?.toIntOrNull()
                        ?.takeIf { !endpoint.has("route_metric") }
                        ?.let { endpoint.addProperty("route_metric", it) }
                }
                "route-ipv6" -> args.firstOrNull()?.takeIf { it.contains('/') }?.let { prefix ->
                    if (!routes.contains(com.google.gson.JsonPrimitive(prefix))) {
                        routes.add(prefix)
                    }
                }
                "route-gateway" -> args.firstOrNull()?.takeIf { isIpLiteral(it) }
                    ?.let { endpoint.addProperty("route_gateway", it) }
                "route-metric" -> args.firstOrNull()?.toIntOrNull()
                    ?.let { endpoint.addProperty("route_metric", it) }
                "static-challenge" -> {
                    args.getOrNull(0)?.let { endpoint.addProperty("static_challenge", it) }
                    if (args.getOrNull(1) == "1") {
                        endpoint.addProperty("static_challenge_echo", true)
                    }
                }
                "peer-fingerprint" -> args.firstOrNull()?.let { raw ->
                    // The endpoint wants the bare lowercase hex digest.
                    val hex = raw.replace(":", "").replace(" ", "").lowercase()
                    if (hex.matches(Regex("^[0-9a-f]{64}$"))) peerFingerprints.add(hex)
                }
                "tls-groups" -> args.firstOrNull()?.let {
                    tls.addProperty("groups", it.uppercase())
                }
                // Everything else (dev, nobind, persist-*, verb, script hooks,
                // route/dhcp pushes the endpoint negotiates itself) has no
                // endpoint field and is intentionally not translated.
            }
        }

        if (remotes.isEmpty()) return null
        // sing-box documents `server` as conflicting with `servers`: writing
        // both makes it refuse the whole config, so a multi-remote profile
        // (a provider's TCP/UDP port ladder) died before dialling anything.
        if (remotes.size > 1) {
            endpoint.add("servers", JsonArray().apply {
                remotes.forEach { remote ->
                    add(JsonObject().apply {
                        addProperty("server", remote.host)
                        addProperty("server_port", remote.port)
                        addProperty("network", remote.network)
                    })
                }
            })
        } else {
            val first = remotes.first()
            endpoint.addProperty("server", first.host)
            endpoint.addProperty("server_port", first.port)
            endpoint.addProperty("network", first.network)
        }
        // allow_compression defaults to "no" in sing-box and conflicts with
        // a non-stub compress/comp-lzo; some provider profiles carry comp-lzo, so
        // without this the endpoint config was rejected outright.
        val compression = endpoint.get("compression")?.asString
        val compressionLzo = endpoint.get("compression_lzo")?.asString
        val wantsCompression = (compression != null && compression != "stub") ||
            (compressionLzo != null && compressionLzo != "no")
        if (wantsCompression && !endpoint.has("allow_compression")) {
            endpoint.addProperty("allow_compression", "asym")
        }
        username?.let { endpoint.addProperty("username", it) }
        password?.let { endpoint.addProperty("password", it) }
        if (pullFilters.size() > 0) endpoint.add("pull_filters", pullFilters)
        if (routes.size() > 0) endpoint.add("routes", routes)
        if (redirectFlags.size() > 0) {
            endpoint.add("redirect_gateway_flags", redirectFlags)
        }
        if (peerFingerprints.size() > 0) tls.add("peer_fingerprint", peerFingerprints)
        // sing-box rejects `cipher` in TLS mode; there it is ALWAYS the
        // fallback data cipher (real OpenVPN and every sing-box reference
        // do this), even when data-ciphers is also present. A server that
        // neither pushes nor announces a cipher — SoftEther servers —
        // kills the session with cipher-negotiation failure when the
        // fallback is missing, which is exactly the
        // `cipher AES-128-CBC` + `data-ciphers AES-128-CBC` shape those
        // servers ship. Only an explicit data-ciphers-fallback overrides it,
        // and only a static-key tunnel keeps `cipher` as `cipher`.
        val plainCipher = cipher?.takeIf { !it.equals("none", ignoreCase = true) }
        if (staticKey != null && blocks["ca"] == null) {
            plainCipher?.let { endpoint.addProperty("cipher", it) }
        } else {
            (explicitFallback ?: plainCipher)?.let {
                endpoint.addProperty("data_ciphers_fallback", it)
            }
        }
        dataCiphers?.takeIf { it.isNotEmpty() }?.let { ciphers ->
            endpoint.add("data_ciphers", JsonArray().apply { ciphers.forEach { add(it) } })
        }
        auth?.takeIf { !it.equals("none", ignoreCase = true) }
            ?.let { endpoint.addProperty("auth", it) }
        // Some providers name their TLS ciphers in hyphenated IANA form
        // (TLS-ECDHE-ECDSA-WITH-AES-256-GCM-SHA384); sing-openvpn only
        // accepts the OpenSSL name or the underscored IANA name, and one
        // unknown token rejects the whole endpoint before anything dials.
        // Translate every token, drop the ones with no supported form,
        // and write no tls.cipher at all when nothing survives.
        // tls-ciphersuites (the TLS 1.3 list) rides the same field: its
        // names translate to the underscored IANA form sing-openvpn knows.
        val translatedCiphers = (
            translateTlsCiphers(tlsCipher) + translateTlsCiphers(tlsCipherSuites)
            ).distinct()
        if (translatedCiphers.isNotEmpty()) {
            tls.addProperty("cipher", translatedCiphers.joinToString(":"))
        }

        val ca = blocks["ca"]
        val cert = blocks["cert"]
        val key = blocks["key"]
        if (staticKey != null && ca == null) {
            endpoint.addProperty("mode", "static_key")
            endpoint.add("static_key", JsonArray().apply {
                staticKey.lines().forEach { add(it) }
            })
            keyDirection?.let {
                endpoint.addProperty("key_direction", if (it == "0") "server" else "client")
            }
        } else {
            if (ca.isNullOrBlank()) return null
            tls.add("certificate", JsonArray().apply { ca.lines().forEach { add(it) } })
            if (!cert.isNullOrBlank() && !key.isNullOrBlank()) {
                tls.add("client_certificate", JsonArray().apply { cert.lines().forEach { add(it) } })
                tls.add("client_key", JsonArray().apply { key.lines().forEach { add(it) } })
            }
            // Inline blocks alone (no tls-auth/tls-crypt directive line)
            // still carry the key; key-direction then sets its direction.
            if (tlsAuthKey == null) tlsAuthKey = blocks["tls-auth"]
            if (tlsAuthDirection == null) tlsAuthDirection = keyDirection
            if (tlsCryptKey == null) tlsCryptKey = blocks["tls-crypt"] ?: blocks["tls-crypt-v2"]
            val controlWrap = JsonObject()
            when {
                tlsCryptKey != null -> {
                    controlWrap.addProperty("type", "tls_crypt")
                    controlWrap.add("key", JsonArray().apply {
                        tlsCryptKey.lines().forEach { add(it) }
                    })
                }
                tlsAuthKey != null -> {
                    controlWrap.addProperty("type", "tls_auth")
                    controlWrap.add("key", JsonArray().apply {
                        tlsAuthKey.lines().forEach { add(it) }
                    })
                    tlsAuthDirection?.let {
                        controlWrap.addProperty("direction", if (it == "0") "server" else "client")
                    }
                }
            }
            if (controlWrap.size() > 0) tls.add("control_wrap", controlWrap)
            endpoint.add("tls", tls)
        }
        return Parsed(remotes, username, password, endpoint)
    }


    /**
     * The supported form of every token in a colon-separated
     * `tls-cipher` / `tls-ciphersuites` value, in order. Unknown or
     * unsupported tokens are dropped, never passed through to a parser
     * that would refuse the whole config over one name.
     */
    internal fun translateTlsCiphers(raw: String?): List<String> =
        raw.orEmpty().split(':').mapNotNull { translateTlsCipher(it) }

    private fun translateTlsCipher(rawToken: String): String? {
        val token = rawToken.trim().uppercase()
        if (token.isEmpty()) return null
        if (token in SUPPORTED_TLS_CIPHERS) return token
        // TLS 1.3 suites in hyphenated IANA form become the underscored
        // IANA name: TLS-AES-256-GCM-SHA384 -> TLS_AES_256_GCM_SHA384.
        // (Their OpenSSL-looking form would name a different, RSA cipher.)
        val underscored = token.replace('-', '_')
        if (underscored in TLS13_CIPHER_SUITES) return underscored
        // Hyphenated IANA to OpenSSL: drop the TLS- prefix and the -WITH-
        // infix, and fuse the AES key size: TLS-ECDHE-ECDSA-WITH-AES-256-
        // GCM-SHA384 -> ECDHE-ECDSA-AES256-GCM-SHA384. The CHACHA20 suites
        // carry no hash suffix in OpenSSL form.
        var translated = token.removePrefix("TLS-").replace("-WITH-", "-")
            .replace("AES-256", "AES256").replace("AES-128", "AES128")
            .replace("-CBC-SHA", "-SHA")
        if (translated.contains("CHACHA20-POLY1305")) {
            translated = translated.removeSuffix("-SHA256")
        }
        if (translated in SUPPORTED_TLS_CIPHERS) return translated
        // Anything left that is already a supported underscored name.
        return underscored.takeIf { it in SUPPORTED_TLS_CIPHERS }
    }

    /**
     * TLS cipher names sing-openvpn accepts: the OpenSSL names and the
     * underscored IANA names of the suites Go's TLS stack can actually
     * negotiate. Anything outside this set (RC4, DES, EXPORT, NULL,
     * CAMELLIA, ARIA, SEED, GOST, PSK suites) is dropped.
     */
    private val TLS13_CIPHER_SUITES = setOf(
        "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384",
        "TLS_CHACHA20_POLY1305_SHA256",
    )

    private val SUPPORTED_TLS_CIPHERS = TLS13_CIPHER_SUITES + setOf(
        // ECDHE + AEAD.
        "ECDHE-ECDSA-AES128-GCM-SHA256", "ECDHE-RSA-AES128-GCM-SHA256",
        "ECDHE-ECDSA-AES256-GCM-SHA384", "ECDHE-RSA-AES256-GCM-SHA384",
        "ECDHE-ECDSA-CHACHA20-POLY1305", "ECDHE-RSA-CHACHA20-POLY1305",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
        // ECDHE + CBC.
        "ECDHE-ECDSA-AES128-SHA", "ECDHE-RSA-AES128-SHA",
        "ECDHE-ECDSA-AES256-SHA", "ECDHE-RSA-AES256-SHA",
        "ECDHE-ECDSA-AES128-SHA256", "ECDHE-RSA-AES128-SHA256",
        "ECDHE-ECDSA-AES256-SHA384", "ECDHE-RSA-AES256-SHA384",
        "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA",
        "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
        "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA",
        "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
        "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384",
        // DHE + AEAD / CBC.
        "DHE-RSA-AES128-GCM-SHA256", "DHE-RSA-AES256-GCM-SHA384",
        "DHE-RSA-CHACHA20-POLY1305",
        "DHE-RSA-AES128-SHA", "DHE-RSA-AES256-SHA",
        "DHE-RSA-AES128-SHA256", "DHE-RSA-AES256-SHA256",
        "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_DHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_DHE_RSA_WITH_AES_128_CBC_SHA",
        "TLS_DHE_RSA_WITH_AES_256_CBC_SHA",
        "TLS_DHE_RSA_WITH_AES_128_CBC_SHA256",
        "TLS_DHE_RSA_WITH_AES_256_CBC_SHA256",
        // RSA key exchange (legacy servers still offer these).
        "AES128-GCM-SHA256", "AES256-GCM-SHA384",
        "AES128-SHA", "AES256-SHA", "AES128-SHA256", "AES256-SHA256",
        "DES-CBC3-SHA",
        "TLS_RSA_WITH_AES_128_GCM_SHA256", "TLS_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_RSA_WITH_AES_128_CBC_SHA", "TLS_RSA_WITH_AES_256_CBC_SHA",
        "TLS_RSA_WITH_AES_128_CBC_SHA256", "TLS_RSA_WITH_AES_256_CBC_SHA256",
        "TLS_RSA_WITH_3DES_EDE_CBC_SHA",
    )

    /**
     * A `route` directive as the endpoint's CIDR plus the arguments after
     * it (gateway, metric). Symbolic routes (vpn_gateway and friends) and
     * host names have no endpoint form and return null, never a guess.
     */
    private fun routePrefix(args: List<String>): Pair<String, List<String>>? {
        val first = args.getOrNull(0) ?: return null
        if (first.contains('/')) {
            return if (isIpLiteral(first.substringBefore('/'))) {
                first to args.drop(1)
            } else {
                null
            }
        }
        if (!isIpLiteral(first)) return null
        val mask = args.getOrNull(1)
        if (mask == null || !isIpLiteral(mask)) return "$first/32" to args.drop(1)
        val bits = mask.split('.').sumOf { part ->
            Integer.bitCount(part.toIntOrNull() ?: return null)
        }
        return "$first/$bits" to args.drop(2)
    }

    private fun isIpLiteral(value: String): Boolean {
        if (value.contains(':')) return value.all { it in "0123456789abcdefABCDEF:." }
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: 256) in 0..255
        }
    }

    // sing-box accepts only "udp" and "tcp"; the OpenVPN spellings udp4,
    // udp6, tcp6-client etc. must collapse to those or the config is refused.
    private fun normalizeNetwork(raw: String): String = when (raw.lowercase()) {
        "tcp", "tcp-client", "tcp4", "tcp4-client", "tcp6", "tcp6-client" -> "tcp"
        else -> "udp"
    }

    /** Splits a directive line honouring double quotes, as OpenVPN itself does. */
    private fun splitDirective(line: String): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var quoted = false
        for (char in line) {
            when {
                char == '"' -> quoted = !quoted
                !quoted && (char == ' ' || char == '\t') -> {
                    if (current.isNotEmpty()) {
                        parts += current.toString()
                        current.clear()
                    }
                }
                else -> current.append(char)
            }
        }
        if (current.isNotEmpty()) parts += current.toString()
        return parts
    }
}
