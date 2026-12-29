package com.v2ray.ang.omni

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.omni.lab.OmniBuiltConfiguration
import com.v2ray.ang.omni.lab.OmniScanTarget
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class OmniScannerTemplate(val guid: String, val profile: ProfileItem)

/** MMKV remains the owner of profile persistence; scanner results never become a second profile database. */
class OmniScannerRepository {
    suspend fun templates(): List<OmniScannerTemplate> = withContext(Dispatchers.IO) {
        MmkvManager.decodeAllServerList().mapNotNull { guid ->
            MmkvManager.decodeServerConfig(guid)?.takeIf {
                it.configType in setOf(EConfigType.VLESS, EConfigType.VMESS, EConfigType.TROJAN)
            }?.let { OmniScannerTemplate(guid, it) }
        }.sortedBy { it.profile.remarks.ifBlank { it.guid } }
    }

    /** Existing Cloudflare/WARP/MASQUE profiles whose endpoint the scanner may update in place. */
    suspend fun warpProfiles(): List<OmniScannerTemplate> = withContext(Dispatchers.IO) {
        MmkvManager.decodeAllServerList().mapNotNull { guid ->
            MmkvManager.decodeServerConfig(guid)?.takeIf { profile ->
                when (profile.configType) {
                    EConfigType.WIREGUARD, EConfigType.MASQUE -> true
                    // Two-hop Aether modes keep their endpoints inside the core;
                    // only single-hop MASQUE/WireGuard profiles take a peer here.
                    EConfigType.AETHER -> !AetherProtocol.fromString(profile.aetherProtocol).twoHops
                    else -> false
                }
            }?.let { OmniScannerTemplate(guid, it) }
        }.sortedBy { it.profile.remarks.ifBlank { it.guid } }
    }

    /**
     * Applies a measured best endpoint to every existing WARP/MASQUE profile,
     * changing only server/port and keeping keys, remarks and subscription.
     * Returns how many profiles were updated; failures roll back nothing
     * because each profile write is independent and re-readable.
     */
    suspend fun applyEndpointToWarpProfiles(target: OmniScanTarget): Int = withContext(Dispatchers.IO) {
        var updated = 0
        warpProfiles().forEach { template ->
            val current = MmkvManager.decodeServerConfig(template.guid) ?: return@forEach
            if (current.configType != template.profile.configType) return@forEach
            val changed = current.copy(
                server = target.host,
                serverPort = target.port.toString(),
                description = null,
            )
            MmkvManager.encodeServerConfig(template.guid, changed)
            updated++
        }
        updated
    }

    suspend fun saveBuilt(configurations: List<OmniBuiltConfiguration>): List<String> = withContext(Dispatchers.IO) {
        val saved = ArrayList<String>(configurations.size)
        try {
            configurations.forEach { built ->
                val guid = Utils.getUuid()
                MmkvManager.encodeServerConfig(guid, built.profile)
                saved += guid
            }
            saved
        } catch (error: Exception) {
            saved.forEach { guid ->
                runCatching { MmkvManager.removeServer(guid) }
                    .onFailure { rollback -> LogUtil.e("Omni", "Scanner save rollback failed for $guid", rollback) }
            }
            throw error
        }
    }
}
