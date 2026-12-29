package com.v2ray.ang.omni.dns

import com.v2ray.ang.AppConfig
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.omni.OmniScannerTemplate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OmniDnsScannerRepository {
    suspend fun templates(): List<OmniScannerTemplate> = withContext(Dispatchers.IO) {
        MmkvManager.decodeAllServerList().mapNotNull { guid ->
            MmkvManager.decodeServerConfig(guid)?.takeIf { it.configType == EConfigType.DNSTT || it.configType == EConfigType.MASTERDNS }
                ?.let { OmniScannerTemplate(guid, it) }
        }.sortedBy { it.profile.remarks.ifBlank { it.guid } }
    }

    /**
     * Applies a measured best resolver to the app's own DNS settings: the
     * remote (proxied) DNS becomes the winning transport endpoint (a DoH URL
     * when DoH really won, otherwise the plain resolver IP) and the VPN DNS
     * becomes the resolver IP. Only values the settings parser accepts are
     * written, and the previous values are returned for display/undo context.
     */
    suspend fun applyResolverToAppSettings(
        resolverHost: String,
        remoteDnsValue: String,
    ): Pair<String?, String?> = withContext(Dispatchers.IO) {
        require(resolverHost.isNotBlank() && remoteDnsValue.isNotBlank())
        val previousRemote = MmkvManager.decodeSettingsString(AppConfig.PREF_REMOTE_DNS)
        val previousVpn = MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_DNS)
        MmkvManager.encodeSettings(AppConfig.PREF_REMOTE_DNS, remoteDnsValue)
        MmkvManager.encodeSettings(AppConfig.PREF_VPN_DNS, resolverHost)
        previousRemote to previousVpn
    }

    suspend fun applyResolver(guid: String, candidate: com.v2ray.ang.dto.entities.ProfileItem) = withContext(Dispatchers.IO) {
        val current = MmkvManager.decodeServerConfig(guid)
        require(current?.configType == candidate.configType && current.configType in setOf(EConfigType.DNSTT, EConfigType.MASTERDNS)) {
            "The selected DNS profile no longer exists or changed type"
        }
        // Keep identity, remarks and subscription; only the measured resolver and its matching metadata change.
        MmkvManager.encodeServerConfig(guid, candidate.copy(subscriptionId = current.subscriptionId))
    }
}
