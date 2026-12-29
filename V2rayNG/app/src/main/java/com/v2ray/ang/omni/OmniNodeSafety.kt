package com.v2ray.ang.omni

/**
 * Item 14 (second half): spotting Xray nodes that would carry traffic without the protection
 * their name implies — no TLS on a public network, allowInsecure, "none" encryption, and kin.
 *
 * Pure field-in / verdict-out so the rules can be tested without MMKV or a phone. The Activity
 * maps each stored profile into [OmniNodeFields]; nothing here reads storage or the network.
 */

enum class OmniNodeRisk { HIGH, WARN }

enum class OmniNodeIssue {
    /** allowInsecure with no pinned CA: any box on the path can impersonate the server. */
    ALLOW_INSECURE,

    /** VMess/VLESS/Trojan with no TLS or REALITY transport security. */
    NO_TRANSPORT_SECURITY,

    /** VMess/Shadowsocks cipher set to none/plain: the payload itself is not encrypted. */
    NO_ENCRYPTION,

    /** A SOCKS/HTTP profile pointing at a public server: credentials and traffic go in clear. */
    PLAINTEXT_PROXY,

    /** REALITY selected but no public key stored: the handshake cannot authenticate the server. */
    REALITY_WITHOUT_KEY,

    /** TLS selected but certificate verification weakened by a missing SNI on an IP literal. */
    TLS_IP_WITHOUT_SNI,
}

data class OmniNodeFields(
    val configType: String,
    val server: String?,
    val security: String?,
    val method: String?,
    val insecure: Boolean?,
    val pinnedCA256: String?,
    val publicKey: String?,
    val sni: String?,
)

data class OmniNodeVerdict(
    val issues: List<OmniNodeIssue>,
) {
    val risk: OmniNodeRisk?
        get() = when {
            issues.any {
                it == OmniNodeIssue.ALLOW_INSECURE ||
                    it == OmniNodeIssue.NO_ENCRYPTION ||
                    it == OmniNodeIssue.PLAINTEXT_PROXY
            } -> OmniNodeRisk.HIGH
            issues.isNotEmpty() -> OmniNodeRisk.WARN
            else -> null
        }

    val unsafe: Boolean get() = issues.isNotEmpty()
}

object OmniNodeSafety {

    private val tlsLike = setOf("tls", "reality", "xtls")

    fun inspect(fields: OmniNodeFields): OmniNodeVerdict {
        val type = fields.configType.uppercase()
        val security = fields.security?.trim()?.lowercase().orEmpty()
        val method = fields.method?.trim()?.lowercase().orEmpty()
        val issues = mutableListOf<OmniNodeIssue>()

        // allowInsecure only stops being a hole when a CA fingerprint is pinned instead.
        if (fields.insecure == true && fields.pinnedCA256.isNullOrBlank()) {
            issues += OmniNodeIssue.ALLOW_INSECURE
        }

        when (type) {
            "VMESS", "VLESS", "TROJAN" -> {
                if (security !in tlsLike) {
                    issues += OmniNodeIssue.NO_TRANSPORT_SECURITY
                }
            }
            "SOCKS", "HTTP" -> {
                // Loopback is the on-phone engine hop (e.g. the Firefox row), not a public leak.
                if (!isLoopback(fields.server) && security !in tlsLike) {
                    issues += OmniNodeIssue.PLAINTEXT_PROXY
                }
            }
        }

        if ((type == "VMESS" || type == "SHADOWSOCKS") && (method == "none" || method == "plain")) {
            issues += OmniNodeIssue.NO_ENCRYPTION
        }

        if (security == "reality" && fields.publicKey.isNullOrBlank()) {
            issues += OmniNodeIssue.REALITY_WITHOUT_KEY
        }

        if (security == "tls" && fields.sni.isNullOrBlank() && isIpLiteral(fields.server)) {
            issues += OmniNodeIssue.TLS_IP_WITHOUT_SNI
        }

        return OmniNodeVerdict(issues)
    }

    fun isLoopback(server: String?): Boolean {
        val host = server?.trim()?.lowercase()?.removeSurrounding("[", "]") ?: return false
        return host == "localhost" || host == "::1" || host.startsWith("127.")
    }

    fun isIpLiteral(server: String?): Boolean {
        val host = server?.trim()?.removeSurrounding("[", "]") ?: return false
        if (host.contains(':')) return true // IPv6 literal
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all(Char::isDigit) }
    }
}
