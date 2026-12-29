package com.v2ray.ang.omni

import com.v2ray.ang.AppConfig.DEFAULT_SUBSCRIPTION_ID
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class OmniCatalogProfile(
    val guid: String,
    val profile: ProfileItem,
)

data class OmniCatalogSubscription(
    val id: String,
    val name: String,
    val profiles: List<OmniCatalogProfile>,
)

/** Loads existing MMKV subscriptions directly; readers never create a shadow profile store. */
class OmniProfileCatalogRepository {
    suspend fun loadSubscriptions(): List<OmniCatalogSubscription> = withContext(Dispatchers.IO) {
        val stored = MmkvManager.decodeSubscriptions()
        val subscriptions = stored.map { subscription ->
            OmniCatalogSubscription(subscription.guid, subscription.subscription.remarks, loadProfiles(subscription.guid))
        }.toMutableList()
        // Manual imports and scanner-built profiles can live in the default group without a SubscriptionItem.
        if (stored.none { it.guid == DEFAULT_SUBSCRIPTION_ID }) {
            subscriptions.add(0, OmniCatalogSubscription(DEFAULT_SUBSCRIPTION_ID, "", loadProfiles(DEFAULT_SUBSCRIPTION_ID)))
        }
        subscriptions
    }

    private fun loadProfiles(subscriptionId: String): List<OmniCatalogProfile> =
        MmkvManager.decodeServerList(subscriptionId).asSequence()
            .distinct()
            .mapNotNull { guid ->
                MmkvManager.decodeServerConfig(guid)?.let { OmniCatalogProfile(guid, it) }
            }
            .toList()
}
