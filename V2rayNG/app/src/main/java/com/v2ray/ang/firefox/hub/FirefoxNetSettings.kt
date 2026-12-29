package com.v2ray.ang.firefox.hub

/**
 * The network rescue settings of the Firefox engine, as the screen shows and changes them.
 *
 * The engine (libfirefox) already owns the hard parts — encrypted DNS racing, TLS ClientHello
 * splitting, the Cloudflare-Worker/PHP relay for Mozilla's HTTP 451 region refusal, and the
 * `.ir` + local-network bypass routing — but it ships with the ClientHello split **off** and the
 * bypass routing **off**, which is exactly why signing in on an ordinary filtered connection
 * used to hang unless another VPN was already up. This object is the pure decision layer that
 * fixes that from the app side: what the one-time rescue defaults are, and how the split
 * escalates when a sign-in still cannot get through. The ViewModel merges [patch] into the
 * engine's live settings object and writes it back; nothing here touches Android or JSON, so
 * the decisions stay unit-testable.
 */
object FirefoxNetSettings {

    /** ClientHello split modes the engine accepts (`network.hello_split`). */
    const val HELLO_OFF = "off"
    const val HELLO_FIRST_BYTE = "first-byte"
    const val HELLO_SNI = "sni"
    const val HELLO_RECORD = "record"

    /**
     * Encrypted DNS first (DoH, then DoT), plain UDP to the same resolvers raced behind them as
     * a rescue for networks that reset encrypted DNS outright. Mirrors the engine's own default
     * list; written explicitly so an older saved config with an empty or system-only list is
     * repaired instead of trusted.
     */
    val RESCUE_DNS_SERVERS = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/dns-query",
        "https://9.9.9.9/dns-query",
        "tls://1.1.1.1",
        "tls://8.8.8.8",
        "udp://1.1.1.1",
        "udp://8.8.8.8",
        "udp://9.9.9.9",
    )

    /** What the screen reads back from the engine's settings, in one flat shape. */
    data class Snapshot(
        val relayUrl: String = "",
        val relayEnabled: Boolean = true,
        val sharedRelayEnabled: Boolean = true,
        val helloSplit: String = HELLO_OFF,
        val dnsServers: List<String> = emptyList(),
        val fallbackToSystem: Boolean = true,
        val routingEnabled: Boolean = false,
        val routingRegion: String = "",
        val switchThresholdPercent: Double = 95.0,
        val transport: String = "h2",
    ) {
        /** The personal relay is armed: an address is set and its switch is on. */
        val relayArmed: Boolean get() = relayEnabled && relayUrl.isNotBlank()

        /** True when name resolution has an encrypted path to try before plain DNS. */
        val encryptedDns: Boolean
            get() = dnsServers.any { it.startsWith("https://") || it.startsWith("tls://") }
    }

    /**
     * The one-time rescue defaults, applied the first time the rebuilt screen meets an engine.
     *
     * Only fields that are still at the engine's shipped defaults are touched, so a person who
     * already tuned something keeps it: the split turns on (it was off), encrypted DNS is
     * restored when the list lost it, the shared relay pool is armed, and the Iran bypass
     * routing turns on. A relay address the person set is never overwritten.
     *
     * @return the patch to merge, or an empty map when nothing needs rescuing.
     */
    fun rescuePatch(current: Snapshot): Map<String, Map<String, Any>> {
        val network = LinkedHashMap<String, Any>()
        val dns = LinkedHashMap<String, Any>()
        val routing = LinkedHashMap<String, Any>()
        if (current.helloSplit.isBlank() || current.helloSplit == HELLO_OFF) {
            network["hello_split"] = HELLO_SNI
        }
        if (!current.sharedRelayEnabled) network["shared_relay_enabled"] = true
        if (!current.encryptedDns) dns["servers"] = RESCUE_DNS_SERVERS
        if (!current.fallbackToSystem) dns["fallback_to_system"] = true
        if (!current.routingEnabled) {
            routing["enabled"] = true
            if (current.routingRegion.isBlank()) routing["region"] = "ir"
        }
        return buildMap {
            if (network.isNotEmpty()) put("network", network)
            if (dns.isNotEmpty()) put("dns", dns)
            if (routing.isNotEmpty()) put("routing", routing)
        }
    }

    /**
     * The next stronger ClientHello split after [current], or null at the top of the ladder.
     *
     * A sign-in that fails on the network escalates one rung and asks the person to retry,
     * instead of failing the same way forever: whole hello → cut inside the SNI → two TLS
     * records cut inside the SNI.
     */
    fun escalateHelloSplit(current: String): String? = when (current) {
        "", HELLO_OFF, HELLO_FIRST_BYTE -> HELLO_SNI
        HELLO_SNI -> HELLO_RECORD
        else -> null
    }

    /** Whether a sign-in failure code is a network/filter failure worth escalating for. */
    fun isNetworkFailure(errorCode: String): Boolean =
        errorCode in setOf("network", "blocked", "token_blocked")

    /** A relay address the engine will accept: an https URL, trimmed; "" clears the relay. */
    fun normalizeRelayUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        if (!value.startsWith("https://", ignoreCase = true)) return null
        val host = value.removePrefix("https://").removePrefix("HTTPS://")
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if (host.isBlank() || host.contains(' ') || !host.contains('.')) return null
        return value
    }

    /** The settings patch for the relay field and its switch. */
    fun relayPatch(url: String, enabled: Boolean): Map<String, Map<String, Any>> = mapOf(
        "network" to mapOf(
            "api_relay" to url,
            "api_relay_enabled" to enabled,
        ),
    )

    /** The settings patch for one boolean in one section. */
    fun togglePatch(section: String, key: String, value: Boolean): Map<String, Map<String, Any>> =
        mapOf(section to mapOf(key to value))

    /** The settings patch for the ClientHello split mode. */
    fun helloSplitPatch(mode: String): Map<String, Map<String, Any>> =
        mapOf("network" to mapOf("hello_split" to mode))

    /** The settings patch for the account-rotation threshold, kept inside a sane band. */
    fun switchThresholdPatch(percent: Double): Map<String, Map<String, Any>> =
        mapOf("accounts" to mapOf("switch_threshold_percent" to percent.coerceIn(50.0, 99.0)))

    /** The settings patch for the Iran/local bypass routing switch. */
    fun routingPatch(enabled: Boolean, region: String): Map<String, Map<String, Any>> {
        val routing = LinkedHashMap<String, Any>()
        routing["enabled"] = enabled
        if (enabled && region.isBlank()) routing["region"] = "ir"
        return mapOf("routing" to routing)
    }
}
