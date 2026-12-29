package com.v2ray.ang.omni.engines

import com.google.gson.Gson
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The removal boundaries: 1.0.10 (VPN Gate, Riseup, AmneziaWG) and
 * 1.0.11 (the account WireGuard engine and the two bring-your-own-server
 * sidecars) profiles go; an imported `.ovpn` profile and the user's own
 * WireGuard profile stay.
 */
class RemovedEngineMigrationTest {

    @Test
    fun amneziaProfileIsRemoved() {
        assertTrue(
            RemovedEngineMigration.isRemoved1010Profile(
                """{"configType":"AMNEZIAWG","server":"old.example.com"}""",
                groupRemarks = null,
            ),
        )
    }

    @Test
    fun nativeMarkerOpenVpnProfileIsRemovedWhereverItSits() {
        assertTrue(
            RemovedEngineMigration.isRemoved1010Profile(
                """{"configType":"OPENVPN","coreEngine":"openvpn-native"}""",
                groupRemarks = "My group",
            ),
        )
    }

    @Test
    fun groupedOpenVpnProfileIsRemovedEvenWithoutMarker() {
        val raw = """{"configType":"OPENVPN","remarks":"old gateway"}"""
        assertTrue(RemovedEngineMigration.isRemoved1010Profile(raw, "VPN Gate"))
        assertTrue(RemovedEngineMigration.isRemoved1010Profile(raw, "Riseup"))
    }

    @Test
    fun importedOvpnProfileIsKept() {
        // No native marker, no such group: the user's own .ovpn import,
        // dialled by sing-box.
        assertFalse(
            RemovedEngineMigration.isRemoved1010Profile(
                """{"configType":"OPENVPN","remarks":"My provider","openvpnConfig":"client"}""",
                groupRemarks = null,
            ),
        )
        assertFalse(
            RemovedEngineMigration.isRemoved1010Profile(
                """{"configType":"OPENVPN","coreEngine":"singbox"}""",
                groupRemarks = "Imported",
            ),
        )
    }

    @Test
    fun otherProfilesAndUnreadablePayloadsAreKept() {
        assertFalse(
            RemovedEngineMigration.isRemoved1010Profile(
                """{"configType":"WIREGUARD","remarks":"WG NL"}""",
                groupRemarks = "Mine",
            ),
        )
        assertFalse(RemovedEngineMigration.isRemoved1010Profile(null, "VPN Gate"))
        assertFalse(RemovedEngineMigration.isRemoved1010Profile("not json", "Riseup"))
        assertFalse(RemovedEngineMigration.isRemoved1010Profile("{}", null))
    }

    @Test
    fun wireguardParametersReadsThePreRenameStoredName() {
        // A WireGuard profile saved before 1.0.10 carries its keepalive
        // under the field's old stored name; it must survive the rename,
        // and a re-save writes only the new name.
        val stored = """{"configType":"WIREGUARD","remarks":"WG NL",""" +
            """"amneziaParameters":"{\"persistent_keepalive_interval\":60}"}"""
        val profile = Gson().fromJson(stored, ProfileItem::class.java)
        assertEquals(EConfigType.WIREGUARD, profile.configType)
        assertEquals(
            """{"persistent_keepalive_interval":60}""",
            profile.wireguardParameters,
        )
        val resaved = Gson().toJson(profile)
        assertTrue(resaved.contains(""""wireguardParameters":"""))
        assertFalse(resaved.contains("amneziaParameters"))
    }

    @Test
    fun removed1011SidecarProfilesAreRemoved() {
        assertTrue(
            RemovedEngineMigration.isRemoved1011Profile(
                """{"configType":"MIERU","server":"old.example.com"}""",
                groupRemarks = null,
            ),
        )
        assertTrue(
            RemovedEngineMigration.isRemoved1011Profile(
                """{"configType":"OLCRTC","server":"room42"}""",
                groupRemarks = "Mine",
            ),
        )
    }

    @Test
    fun removed1011AccountWireguardProfileIsRemovedOnlyInItsGroup() {
        val raw = """{"configType":"WIREGUARD","remarks":"Proton NL"}"""
        assertTrue(RemovedEngineMigration.isRemoved1011Profile(raw, "Proton"))
        // The same remarks in the user's own group: their profile, kept.
        assertFalse(RemovedEngineMigration.isRemoved1011Profile(raw, "Mine"))
        assertFalse(RemovedEngineMigration.isRemoved1011Profile(raw, null))
        // A differently-named WireGuard profile in that group is kept too.
        assertFalse(
            RemovedEngineMigration.isRemoved1011Profile(
                """{"configType":"WIREGUARD","remarks":"Home server"}""",
                groupRemarks = "Proton",
            ),
        )
        assertFalse(RemovedEngineMigration.isRemoved1011Profile(null, "Proton"))
        assertFalse(RemovedEngineMigration.isRemoved1011Profile("not json", "Proton"))
    }
}
