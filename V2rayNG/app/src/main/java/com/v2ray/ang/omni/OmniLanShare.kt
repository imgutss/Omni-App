package com.v2ray.ang.omni

import com.v2ray.ang.dto.entities.RulesetItem
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

/**
 * Item 12: Share on LAN and the ".ir bypass" switch, wired to the mechanisms the app already
 * has instead of parallel ones:
 *
 * - Sharing is the existing `PREF_PROXY_SHARING` setting. [com.v2ray.ang.core.CoreConfigManager]
 *   already drops the loopback bind on the SOCKS inbound (and the cloned HTTP inbound on
 *   non-Xray cores) when it is on; this file only finds the addresses a person can type into
 *   another device and the Activity flips that one setting.
 * - The .ir bypass is a routing ruleset like every other rule (the Iran preset ships
 *   "Bypass Iran domains" = `domain:ir` + `geosite:category-ir` → direct). The switch enables
 *   or disables that stored rule, creating it only when no such rule exists, so the routing
 *   screen and this switch always show the same truth.
 */
object OmniLanShare {

    /** The remark the Iran preset gives the rule; reused so the two never look like strangers. */
    const val IR_RULE_REMARKS = "Bypass Iran domains"

    private val irDomains = listOf("domain:ir", "geosite:category-ir")

    /** True when a stored direct rule already covers .ir domains. */
    fun isIrBypassRule(rule: RulesetItem): Boolean =
        rule.outboundTag == "direct" &&
            rule.domain.orEmpty().any { it.trim().lowercase() in irDomains }

    /** Whether the .ir bypass is currently in force in [rules]. */
    fun irBypassEnabled(rules: List<RulesetItem>): Boolean =
        rules.any { isIrBypassRule(it) && it.enabled }

    /**
     * [rules] with the .ir bypass turned [enabled] on or off. Existing matching rules are
     * toggled in place (never duplicated, never reordered); when none exists and the switch is
     * turned on, the preset's rule is inserted at the front so it wins over later catch-alls.
     * Turning it off with no matching rule changes nothing.
     */
    fun withIrBypass(rules: List<RulesetItem>, enabled: Boolean): List<RulesetItem> {
        if (rules.none { isIrBypassRule(it) }) {
            if (!enabled) return rules
            val created = RulesetItem(
                id = UUID.randomUUID().toString(),
                remarks = IR_RULE_REMARKS,
                domain = irDomains,
                outboundTag = "direct",
                enabled = true,
            )
            return listOf(created) + rules
        }
        return rules.map { rule ->
            if (isIrBypassRule(rule)) rule.copy(enabled = enabled) else rule
        }
    }

    /**
     * The phone's IPv4 addresses on real interfaces (Wi-Fi, hotspot, Ethernet), loopback and
     * down interfaces excluded — the addresses another device on the same network can dial.
     * Empty when the phone is on no LAN at all; the UI must say so instead of inventing one.
     */
    fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .filter { !it.startsWith("127.") && !it.startsWith("169.254.") }
            .distinct()
            .sorted()
    }.getOrDefault(emptyList())
}
