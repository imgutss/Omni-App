package com.v2ray.ang.omni

import com.v2ray.ang.dto.entities.RulesetItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OmniLanShareTest {

    private fun iranRule(enabled: Boolean) = RulesetItem(
        id = "iran",
        remarks = "Bypass Iran domains",
        domain = listOf("domain:ir", "geosite:category-ir"),
        outboundTag = "direct",
        enabled = enabled,
    )

    private fun otherRule() = RulesetItem(
        id = "ads",
        remarks = "Block ads",
        domain = listOf("geosite:category-ads-all"),
        outboundTag = "block",
        enabled = true,
    )

    @Test
    fun existingIranRuleIsToggledInPlaceNotDuplicated() {
        val rules = listOf(otherRule(), iranRule(enabled = true))
        assertTrue(OmniLanShare.irBypassEnabled(rules))

        val off = OmniLanShare.withIrBypass(rules, enabled = false)
        assertEquals(2, off.size)
        assertFalse(OmniLanShare.irBypassEnabled(off))
        assertTrue(off.first { it.id == "ads" }.enabled)

        val on = OmniLanShare.withIrBypass(off, enabled = true)
        assertEquals(2, on.size)
        assertTrue(OmniLanShare.irBypassEnabled(on))
    }

    @Test
    fun missingIranRuleIsCreatedAtFrontWhenTurnedOn() {
        val rules = listOf(otherRule())
        assertFalse(OmniLanShare.irBypassEnabled(rules))

        val on = OmniLanShare.withIrBypass(rules, enabled = true)
        assertEquals(2, on.size)
        assertTrue(OmniLanShare.isIrBypassRule(on.first()))
        assertTrue(OmniLanShare.irBypassEnabled(on))
    }

    @Test
    fun turningOffWithNoIranRuleChangesNothing() {
        val rules = listOf(otherRule())
        assertEquals(rules, OmniLanShare.withIrBypass(rules, enabled = false))
    }

    @Test
    fun proxyRuleForIrDomainsIsNotTheBypass() {
        val proxied = iranRule(enabled = true).copy(outboundTag = "proxy")
        assertFalse(OmniLanShare.irBypassEnabled(listOf(proxied)))
    }
}
