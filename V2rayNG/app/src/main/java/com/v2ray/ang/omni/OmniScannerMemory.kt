package com.v2ray.ang.omni

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.omni.lab.OmniDefaultEdgeProbe
import com.v2ray.ang.omni.lab.OmniEdgeProbeResult
import com.v2ray.ang.omni.lab.OmniProbeMode
import com.v2ray.ang.omni.lab.OmniProbeOptions
import com.v2ray.ang.omni.lab.OmniRememberedEndpoint
import com.v2ray.ang.omni.lab.OmniTargetParser
import com.v2ray.ang.omni.lab.bestOmniRemembered
import com.v2ray.ang.omni.lab.decodeOmniRemembered
import com.v2ray.ang.omni.lab.encodeOmniRemembered
import com.v2ray.ang.omni.lab.mergeOmniRemembered
import com.v2ray.ang.util.LogUtil
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Per-network scanner memory. Results are stored separately for each network
 * the phone actually joins, so the best endpoint on home Wi-Fi is never
 * assumed to be the best on mobile data. The network key is a hash of the
 * transport, interface and the DNS servers the network handed out — no SSID
 * or location permission is needed and nothing identifying is stored.
 */
object OmniScannerMemory {
    private const val PREF_MEMORY = "omni_scanner_network_memory_v1"
    private const val PREF_GUARDIAN = "omni_scanner_guardian_enabled"
    private const val GUARDIAN_WORK = "omni_scanner_guardian"

    /** Android periodic work cannot run more often than every 15 minutes. */
    const val GUARDIAN_INTERVAL_MINUTES = 15L

    fun networkKey(context: Context): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager?.activeNetwork
        val capabilities = network?.let { manager.getNetworkCapabilities(it) }
        val transports = listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "wifi",
            NetworkCapabilities.TRANSPORT_CELLULAR to "cell",
            NetworkCapabilities.TRANSPORT_ETHERNET to "eth",
            NetworkCapabilities.TRANSPORT_VPN to "vpn",
        ).filter { (transport, _) -> capabilities?.hasTransport(transport) == true }
            .joinToString("+") { it.second }
            .ifBlank { "unknown" }
        val link = network?.let { manager.getLinkProperties(it) }
        val dns = link?.dnsServers?.mapNotNull { it.hostAddress }?.sorted()?.joinToString(",").orEmpty()
        val raw = "$transports|${link?.interfaceName.orEmpty()}|$dns"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    fun remembered(): List<OmniRememberedEndpoint> =
        decodeOmniRemembered(MmkvManager.decodeSettingsString(PREF_MEMORY))

    fun bestForCurrentNetwork(context: Context, limit: Int = 12): List<OmniRememberedEndpoint> =
        bestOmniRemembered(remembered(), networkKey(context), limit)

    /** Stores only endpoints that really answered in this scan, with their measured score. */
    fun remember(context: Context, results: List<OmniEdgeProbeResult>) {
        val key = networkKey(context)
        val now = System.currentTimeMillis()
        val fresh = results.mapNotNull { result ->
            val score = result.score ?: return@mapNotNull null
            val median = result.stats.medianMs ?: return@mapNotNull null
            OmniRememberedEndpoint(key, result.target.endpointId, score, median, now, 1)
        }
        if (fresh.isEmpty()) return
        val merged = mergeOmniRemembered(remembered(), fresh)
        MmkvManager.encodeSettings(PREF_MEMORY, encodeOmniRemembered(merged))
    }

    fun guardianEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_GUARDIAN, false)

    /**
     * Scheduled re-check ("guardian"): periodic work re-probes this network's
     * remembered best endpoints and refreshes their measured scores. Android
     * may defer periodic work (Doze, battery saver) and the floor is
     * [GUARDIAN_INTERVAL_MINUTES] minutes, so this is a best-effort refresh,
     * never a real-time guarantee — the UI says exactly that. It never
     * applies an endpoint to a profile by itself.
     */
    fun setGuardian(context: Context, enabled: Boolean) {
        MmkvManager.encodeSettings(PREF_GUARDIAN, enabled)
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (!enabled) {
            workManager.cancelUniqueWork(GUARDIAN_WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<OmniScannerGuardianWorker>(
            GUARDIAN_INTERVAL_MINUTES, TimeUnit.MINUTES,
        ).setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
        ).build()
        workManager.enqueueUniquePeriodicWork(
            GUARDIAN_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }
}

class OmniScannerGuardianWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!OmniScannerMemory.guardianEnabled()) return Result.success()
        val best = OmniScannerMemory.bestForCurrentNetwork(applicationContext)
        if (best.isEmpty()) return Result.success()
        val probe = OmniDefaultEdgeProbe()
        val results = ArrayList<OmniEdgeProbeResult>(best.size)
        best.forEach { remembered ->
            val plan = OmniTargetParser.parse(remembered.endpointId)
            val seed = plan.targets.firstOrNull() ?: return@forEach
            val target = com.v2ray.ang.omni.lab.OmniScanTarget(
                seed.host, seed.port ?: 443, seed.kind,
            )
            runCatching {
                probe.probe(
                    target,
                    OmniProbeOptions(mode = OmniProbeMode.LAYERED, samples = 2, warmup = 0),
                )
            }.onSuccess { results += it }
                .onFailure { LogUtil.w("Omni", "Guardian re-check failed for ${target.endpointId}", it) }
        }
        if (results.isNotEmpty()) {
            OmniScannerMemory.remember(applicationContext, results)
            OmniOperationNotifier.scanCompleted(
                applicationContext,
                results.size,
                results.count { it.success },
            )
        }
        return Result.success()
    }
}
