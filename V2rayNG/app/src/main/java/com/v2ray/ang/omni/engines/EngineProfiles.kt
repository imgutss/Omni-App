package com.v2ray.ang.omni.engines

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.Utils

/**
 * Shared profile plumbing for the Omni engines (Opera, Tor fetch, fronting).
 *
 * Every engine writes ordinary [ProfileItem] rows into its own named group through
 * [MmkvManager], exactly like the Firefox account row does, so selecting one starts the
 * normal service with the normal kill-switch, stats and per-app rules. Nothing here
 * invents a second storage path.
 */
object EngineProfiles {

    /** Loopback port of the local bridge that speaks TLS to an Opera upstream proxy. */
    const val OPERA_BRIDGE_PORT = 18081

    /** Loopback port of the local MITM domain-fronting proxy. */
    const val FRONTING_PORT = 18083

    /**
     * The guid of the group called [groupName], creating the group on first use.
     * Returns an empty string when the group could not be stored.
     */
    fun ensureGroup(groupName: String): String {
        val existing = MmkvManager.decodeSubscriptions()
            .firstOrNull { it.subscription.remarks == groupName }
        if (existing != null) return existing.guid
        return MmkvManager.tryEncodeSubscription(
            "",
            SubscriptionItem(remarks = groupName),
            listFirst = false,
        ).orEmpty()
    }

    /**
     * Stores [profiles] in the group called [groupName], reusing the guid of a row that
     * already carries the same remarks and server so a refresh updates a row in place
     * instead of piling up duplicates. Returns the guids in the order given.
     */
    fun saveProfiles(groupName: String, profiles: List<ProfileItem>): List<String> {
        val groupId = ensureGroup(groupName)
        if (groupId.isBlank() || profiles.isEmpty()) return emptyList()
        val existingGuids = MmkvManager.decodeServerList(groupId)
        val existingByKey = HashMap<String, String>()
        for (guid in existingGuids) {
            val stored = MmkvManager.decodeServerConfig(guid) ?: continue
            existingByKey[keyOf(stored)] = guid
        }
        val guids = ArrayList<String>(profiles.size)
        val merged = existingGuids.toMutableList()
        for (profile in profiles) {
            profile.subscriptionId = groupId
            val guid = existingByKey[keyOf(profile)] ?: Utils.getUuid()
            MmkvManager.encodeServerConfig(guid, profile)
            if (guid !in merged) merged.add(guid)
            guids.add(guid)
        }
        MmkvManager.encodeServerList(merged, groupId)
        return guids
    }

    /** Stores one profile and returns its guid, or an empty string when storage failed. */
    fun saveProfile(groupName: String, profile: ProfileItem): String =
        saveProfiles(groupName, listOf(profile)).firstOrNull().orEmpty()

    /** Makes [guid] the selected profile, the one the normal service starts. */
    fun select(guid: String) {
        if (guid.isNotBlank()) MmkvManager.setSelectServer(guid)
    }

    private fun keyOf(profile: ProfileItem): String =
        "${profile.configType}|${profile.remarks}|${profile.server.orEmpty()}|${profile.serverPort.orEmpty()}"
}
