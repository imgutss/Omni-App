package com.v2ray.ang.fmt

import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherFingerprint
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherPsiphonTactics
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** PattNG P82-P85 sync: dialMode/finalMask presets live in arrays; this covers the logic behind them. */
class AetherPattngSyncTest {

    private fun profile(block: ProfileItem.() -> Unit) =
        ProfileItem.create(EConfigType.AETHER).apply {
            remarks = "My Node"
            aetherProtocol = AetherProtocol.MASQUE.type
            block()
        }

    @Test
    fun masqueSniListIsNormalised() {
        assertEquals("a.example,b.example", AetherFmt.masqueSniOf(" a.example , b.example "))
        assertEquals("a.example.,b.example", AetherFmt.masqueSniOf("a.example.,b.example,a.example"))
        assertEquals("auto", AetherFmt.masqueSniOf(" AUTO "))
        assertNull(AetherFmt.masqueSniOf("a.example,auto"))
        assertNull(AetherFmt.masqueSniOf(""))
    }

    @Test
    fun scanNameGoesFirst() {
        assertEquals("b.example,a.example,c.example", AetherFmt.withMasqueSniFirst("a.example,b.example,c.example", "b.example"))
        assertEquals("imagedelivery.net", AetherFmt.withMasqueSniFirst("auto", "imagedelivery.net"))
    }

    @Test
    fun nat64SettingIsNormalised() {
        assertEquals("", AetherFmt.nat64Of("Auto"))
        assertEquals("off", AetherFmt.nat64Of(" OFF "))
        assertEquals("NL,GB", AetherFmt.nat64Of(" nl , GB ,NL"))
        assertNull(AetherFmt.nat64Of("XX"))
    }

    @Test
    fun psiphonTacticsRoundTripThroughLink() {
        val config = profile { aetherPsiphon = "chain"; aetherPsiphonTactics = "on" }
        val link = EConfigType.AETHER.protocolScheme + AetherFmt.toUri(config)
        assertEquals("on", AetherFmt.parse(link)?.aetherPsiphonTactics)
        val auto = profile { aetherPsiphon = "chain"; aetherPsiphonTactics = "auto" }
        val autoLink = EConfigType.AETHER.protocolScheme + AetherFmt.toUri(auto)
        assertNull(AetherFmt.parse(autoLink)?.aetherPsiphonTactics)
    }

    @Test
    fun psiphonTacticsReachCoreArguments() {
        val args = AetherCoreManager.buildArguments(
            profile { aetherPsiphon = "chain"; aetherPsiphonTactics = "off" }, 10819
        )
        val index = args.indexOf("--psiphon-tactics")
        assertTrue(index >= 0)
        assertEquals("0", args[index + 1])
        val idle = AetherCoreManager.buildArguments(profile { aetherPsiphonTactics = "on" }, 10819)
        assertFalse("--psiphon-tactics" in idle)
    }

    @Test
    fun handshakeRegionIsUppercaseTwoLetters() {
        assertEquals("DE", AetherCoreManager.handshakeRegionOf(" de "))
        assertNull(AetherCoreManager.handshakeRegionOf("socks5://127.0.0.1:1080"))
        assertNull(AetherCoreManager.handshakeRegionOf(null))
    }

    @Test
    fun fingerprintsDefaultToNoShuffleWithShuffleVariants() {
        assertFalse(AetherFingerprint.CHROME.permuteExtensions)
        assertTrue(AetherFingerprint.CHROME_SHUFFLE.permuteExtensions)
        assertEquals("chrome-shuffle", AetherFingerprint.CHROME_SHUFFLE.type)
        assertNull(AetherFingerprint.CHROME.serverPadding)
        assertEquals(AetherFingerprint.CHROME, AetherFingerprint.fromString("chrome"))
        assertEquals(AetherFingerprint.GO_SHUFFLE, AetherFingerprint.fromString("go-shuffle"))
    }

    @Test
    fun tacticsEnumMapsToCoreValues() {
        assertNull(AetherPsiphonTactics.AUTO.core)
        assertEquals("0", AetherPsiphonTactics.OFF.core)
        assertEquals("1", AetherPsiphonTactics.ON.core)
        assertEquals(AetherPsiphonTactics.AUTO, AetherPsiphonTactics.fromString("bogus"))
    }
}
