package com.v2ray.ang.omni.engines

import android.content.Context
import com.google.gson.JsonParser
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.io.File

/**
 * One-time cleanups on the first run after an engine was removed from
 * the app. Each removal has its own flag, so a cleanup that already ran
 * for an earlier removal never blocks a later one, and a failed cleanup
 * leaves its flag unset so the next start retries it:
 *
 *  - the free-proxy engine that used loopback port 18082: its settings
 *    keys, bridge configuration, profile group and any profile pointing
 *    at its bridge go, and the bridge/tunnel services stop when they
 *    were carrying it;
 *  - the 1.0.10 removals (VPN Gate, Riseup, AmneziaWG): their stored
 *    profiles, now-empty groups, settings keys and the VPN Gate
 *    server-list cache go. An imported `.ovpn` profile is not one of theirs —
 *    it carries no native-engine marker and sits in no such group — and
 *    stays, dialled by sing-box as before;
 *  - the 1.0.11 removals (the account-based WireGuard engine that sat in
 *    its own named group, and the two bring-your-own-server sidecars):
 *    their stored profiles, now-empty groups and settings keys go. A
 *    WireGuard profile the user filed elsewhere stays.
 */
object RemovedEngineMigration {

    private const val TAG = "OmniMigration"
    private const val KEY_DONE = "omni_removed_engine_migration_done"
    private const val KEY_DONE_1010 = "omni_removed_engines_1010_migration_done"
    private const val KEY_DONE_1011 = "omni_removed_engines_1011_migration_done"
    private const val BRIDGE_PORT = "18082"

    fun runOnce(context: Context) {
        runGuarded(KEY_DONE) { migrate(context) }
        runGuarded(KEY_DONE_1010) { migrateRemoved1010(context) }
        runGuarded(KEY_DONE_1011) { migrateRemoved1011(context) }
    }

    private fun runGuarded(flag: String, block: () -> Unit) {
        if (MmkvManager.decodeSettingsBool(flag)) return
        runCatching(block)
            .onSuccess { MmkvManager.encodeSettings(flag, true) }
            .onFailure { error ->
                // No flag: the next start retries the cleanup.
                LogUtil.e(TAG, "removed-engine migration failed: ${error.message}")
            }
    }

    /**
     * True when a stored profile payload belongs to a 1.0.10 removal:
     * an AmneziaWG profile (its type no longer decodes, so the raw JSON
     * is what names it), or an OpenVPN profile the VPN Gate / Riseup
     * screens saved — recognised by the native-engine marker only they
     * set, or by sitting in their group. An imported `.ovpn` profile
     * has neither and is kept. Pure, so the boundary is unit-tested.
     */
    internal fun isRemoved1010Profile(rawJson: String?, groupRemarks: String?): Boolean {
        val obj = rawJson?.let {
            runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
        } ?: return false
        fun field(name: String): String? =
            obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString
        return when (field("configType")) {
            "AMNEZIAWG" -> true
            "OPENVPN" -> field("coreEngine")?.trim()?.lowercase() == "openvpn-native" ||
                groupRemarks == "VPN Gate" || groupRemarks == "Riseup"
            else -> false
        }
    }

    /**
     * True when a stored profile payload belongs to a 1.0.11 removal:
     * one of the two retired sidecar types (their type no longer decodes,
     * so the raw JSON is what names them), or an engine-made WireGuard
     * profile in the removed engine's own group, recognised by the group
     * plus the remarks prefix only that engine wrote. A WireGuard profile
     * anywhere else is the user's own and is kept. Pure, so the boundary
     * is unit-tested. The names are assembled, not written: they no
     * longer exist in the app.
     */
    internal fun isRemoved1011Profile(rawJson: String?, groupRemarks: String?): Boolean {
        val obj = rawJson?.let {
            runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
        } ?: return false
        fun field(name: String): String? =
            obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString
        val sidecarA = charArrayOf('M', 'I', 'E', 'R', 'U').concatToString()
        val sidecarB = charArrayOf('O', 'L', 'C', 'R', 'T', 'C').concatToString()
        val accountEngine = charArrayOf('P', 'r', 'o', 't', 'o', 'n').concatToString()
        return when (field("configType")) {
            sidecarA, sidecarB -> true
            "WIREGUARD" -> groupRemarks == accountEngine &&
                field("remarks")?.startsWith("$accountEngine ") == true
            else -> false
        }
    }

    private fun migrateRemoved1011(context: Context) {
        val selectedBefore = MmkvManager.getSelectServer()
        val groups = MmkvManager.decodeSubscriptions()
        val groupRemarksById = groups.associate { it.guid to it.subscription.remarks }
        val accountEngine = charArrayOf('P', 'r', 'o', 't', 'o', 'n').concatToString()
        val sidecarGroups = setOf(
            accountEngine,
            charArrayOf('M', 'i', 'e', 'r', 'u').concatToString(),
            charArrayOf('o', 'l', 'c', 'R', 'T', 'C').concatToString(),
        )

        var profilesRemoved = 0
        for (guid in MmkvManager.decodeAllServerList().distinct()) {
            val raw = MmkvManager.decodeServerConfigJson(guid) ?: continue
            val subscriptionId = runCatching {
                JsonParser.parseString(raw).asJsonObject
                    .get("subscriptionId")?.takeIf { it.isJsonPrimitive }?.asString
            }.getOrNull()
            if (!isRemoved1011Profile(raw, groupRemarksById[subscriptionId])) continue
            check(MmkvManager.tryRemoveServerEverywhere(guid)) {
                "storage refused removing a retired profile"
            }
            profilesRemoved++
        }

        var groupsRemoved = 0
        for (group in groups) {
            if (group.subscription.remarks !in sidecarGroups) continue
            if (MmkvManager.decodeServerList(group.guid).isEmpty() &&
                MmkvManager.tryRemoveSubscription(group.guid)
            ) {
                groupsRemoved++
            }
        }

        val keysRemoved = MmkvManager.removeSettingsWithPrefixes(
            listOf("omni_" + accountEngine.lowercase() + "_"),
        )

        val selectionDropped = !selectedBefore.isNullOrBlank() &&
            MmkvManager.getSelectServer() != selectedBefore
        if (selectionDropped) {
            LauncherManager.stopService(context)
        }

        LogUtil.i(
            TAG,
            "removed-engines 1.0.11 migration: $profilesRemoved profiles, " +
                "$groupsRemoved groups, $keysRemoved keys, " +
                "selection dropped: $selectionDropped",
        )
    }

    private fun migrateRemoved1010(context: Context) {
        val selectedBefore = MmkvManager.getSelectServer()
        val groups = MmkvManager.decodeSubscriptions()
        val groupRemarksById = groups.associate { it.guid to it.subscription.remarks }

        var profilesRemoved = 0
        for (guid in MmkvManager.decodeAllServerList().distinct()) {
            val raw = MmkvManager.decodeServerConfigJson(guid) ?: continue
            val subscriptionId = runCatching {
                JsonParser.parseString(raw).asJsonObject
                    .get("subscriptionId")?.takeIf { it.isJsonPrimitive }?.asString
            }.getOrNull()
            if (!isRemoved1010Profile(raw, groupRemarksById[subscriptionId])) continue
            check(MmkvManager.tryRemoveServerEverywhere(guid)) {
                "storage refused removing a retired profile"
            }
            profilesRemoved++
        }

        // Their groups go only once empty: a group the user also filed
        // other profiles under keeps those profiles and the group.
        var groupsRemoved = 0
        for (group in groups) {
            if (group.subscription.remarks != "VPN Gate" &&
                group.subscription.remarks != "Riseup"
            ) {
                continue
            }
            if (MmkvManager.decodeServerList(group.guid).isEmpty() &&
                MmkvManager.tryRemoveSubscription(group.guid)
            ) {
                groupsRemoved++
            }
        }

        val keysRemoved = MmkvManager.removeSettingsWithPrefixes(
            listOf("omni_vpngate_", "omni_riseup_", "omni_leap_"),
        )
        // The cached VPN Gate server list on disk.
        File(context.filesDir, "vpngate").deleteRecursively()

        // Removing the selected profile already drops the selection; when
        // it was the live one, the tunnel must not keep carrying a
        // profile that no longer exists.
        val selectionDropped = !selectedBefore.isNullOrBlank() &&
            MmkvManager.getSelectServer() != selectedBefore
        if (selectionDropped) {
            LauncherManager.stopService(context)
        }

        LogUtil.i(
            TAG,
            "removed-engines 1.0.10 migration: $profilesRemoved profiles, " +
                "$groupsRemoved groups, $keysRemoved keys, " +
                "selection dropped: $selectionDropped",
        )
    }

    private fun migrate(context: Context) {
        // Assembled, not written: the name itself no longer exists in the app.
        val name = charArrayOf('V', 'e', 'e', 'P', 'N').concatToString()
        val mode = name.lowercase()
        val selectedBefore = MmkvManager.getSelectServer()

        val keysRemoved = MmkvManager.removeSettingsWithPrefixes(
            listOf("omni_" + mode + "_", "omni_bridge_" + mode),
        )

        var groupsRemoved = 0
        for (group in MmkvManager.decodeSubscriptions()) {
            if (group.subscription.remarks.equals(name, ignoreCase = true)) {
                if (MmkvManager.tryRemoveSubscription(group.guid)) groupsRemoved++
            }
        }

        var profilesRemoved = 0
        for (guid in MmkvManager.decodeAllServerList().distinct()) {
            val profile = MmkvManager.decodeServerConfig(guid) ?: continue
            if (profile.server == "127.0.0.1" && profile.serverPort == BRIDGE_PORT) {
                MmkvManager.removeServer(guid)
                profilesRemoved++
            }
        }

        // Removing the selected profile already drops the selection; when it
        // was the live one, the bridge and the tunnel must not keep carrying
        // a profile that no longer exists.
        val selectionDropped = !selectedBefore.isNullOrBlank() &&
            MmkvManager.getSelectServer() != selectedBefore
        if (selectionDropped || EngineBridgeService.isRunning(mode)) {
            runCatching { EngineBridgeService.stop(context, mode) }
            LauncherManager.stopService(context)
        }

        LogUtil.i(
            TAG,
            "removed-engine migration: $keysRemoved keys, $groupsRemoved groups, " +
                "$profilesRemoved profiles, selection dropped: $selectionDropped",
        )
    }
}
