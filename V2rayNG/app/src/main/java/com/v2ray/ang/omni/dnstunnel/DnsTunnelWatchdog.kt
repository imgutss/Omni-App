package com.v2ray.ang.omni.dnstunnel

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.DnsttCore
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.core.MasterDnsCore
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.omni.dns.OmniDirectSocksLab
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What the watchdog last observed; shown verbatim on the DNS tunnel page. */
data class DnsTunnelWatchdogState(
    val running: Boolean = false,
    val guid: String? = null,
    val lastCheckAt: Long? = null,
    val lastCheckOk: Boolean? = null,
    val consecutiveFailures: Int = 0,
    val rotations: Int = 0,
    val lastEvent: String? = null,
)

/**
 * Layer 8: connection watchdog. While enabled it probes real HTTP through
 * the live tunnel's own SOCKS listener; after repeated failures it rotates
 * the saved profile to the next remembered healthy resolver set and
 * restarts the service, instead of leaving a dead resolver in place.
 *
 * Honest limits: it runs in the app process (Android may kill it with the
 * app; the QS tile remains the quick on/off), it only guards the selected
 * DNS tunnel profile, and it cannot probe a SOCKS listener that requires
 * auth — that case is reported, never guessed.
 */
object DnsTunnelWatchdog {
    private const val CHECK_INTERVAL_MS = 45_000L
    private const val FAILURES_BEFORE_ROTATE = DnsTunnelGuardLogic.FAILURES_BEFORE_ROTATE
    private const val MAX_ROTATIONS_PER_HOUR = DnsTunnelGuardLogic.MAX_ROTATIONS_PER_HOUR
    private const val PREF_ENABLED = "omni_dns_tunnel_watchdog"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val mutableState = MutableStateFlow(DnsTunnelWatchdogState())
    val state: StateFlow<DnsTunnelWatchdogState> = mutableState.asStateFlow()

    fun isEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        MmkvManager.encodeSettings(PREF_ENABLED, enabled)
        if (enabled) start(context) else stop()
    }

    /** Starts guarding the currently selected profile if it is a DNS tunnel. */
    fun start(context: Context) {
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        job = scope.launch {
            mutableState.value = DnsTunnelWatchdogState(running = true, lastEvent = "watchdog started")
            val rotationTimes = ArrayDeque<Long>()
            try {
                while (isActive) {
                    runCatching { checkOnce(appContext, rotationTimes) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            LogUtil.e(AppConfig.TAG, "DnsTunnelWatchdog: check failed", error)
                        }
                    delay(CHECK_INTERVAL_MS)
                }
            } finally {
                mutableState.value = mutableState.value.copy(running = false)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        mutableState.value = DnsTunnelWatchdogState(running = false, lastEvent = "watchdog stopped")
    }

    private suspend fun checkOnce(context: Context, rotationTimes: ArrayDeque<Long>) {
        val guid = MmkvManager.getSelectServer()
        val profile = guid?.let { MmkvManager.decodeServerConfig(it) }
        val engine = profile?.let { DnsTunnelEngine.ofProfile(it) }
        if (guid == null || profile == null || engine == null || !CoreServiceManager.isRunning()) {
            mutableState.value = mutableState.value.copy(
                guid = guid,
                lastEvent = "waiting: no live DNS tunnel selected",
            )
            return
        }
        if (DnsTunnelProfiles.socksNeedsAuth(profile)) {
            mutableState.value = mutableState.value.copy(
                guid = guid,
                lastEvent = "cannot probe: SOCKS auth is set on this profile",
            )
            return
        }
        val port = if (engine.isMasterFamily) {
            MasterDnsCore.DEFAULT_SOCKS_PORT
        } else {
            DnsttCore.DEFAULT_SOCKS_PORT
        }
        val probe = OmniDirectSocksLab().connectivity(port, DnsTunnelRace.PROOF_URL, timeoutMs = 15_000L)
        val now = System.currentTimeMillis()
        if (probe.success) {
            mutableState.value = mutableState.value.copy(
                guid = guid,
                lastCheckAt = now,
                lastCheckOk = true,
                consecutiveFailures = 0,
                lastEvent = "traffic proven (${probe.ttfbMs ?: -1} ms)",
            )
            return
        }
        val failures = mutableState.value.consecutiveFailures + 1
        mutableState.value = mutableState.value.copy(
            guid = guid,
            lastCheckAt = now,
            lastCheckOk = false,
            consecutiveFailures = failures,
            lastEvent = "probe failed $failures/$FAILURES_BEFORE_ROTATE: ${probe.error ?: "no response"}",
        )
        if (failures < FAILURES_BEFORE_ROTATE) return

        while (rotationTimes.isNotEmpty() && now - rotationTimes.first() > 3600_000L) {
            rotationTimes.removeFirst()
        }
        val current = DnsTunnelProfiles.resolversOf(profile)
        // Proven-against-this-server resolvers outrank merely-healthy ones.
        val proven = DnsResolverDiscovery.provenResolvers(
            context, engine.id, DnsTunnelProfiles.domainOf(profile),
        )
        val remembered = DnsResolverDiscovery.remembered(context)
        val rotated = DnsTunnelGuardLogic.rotatedResolvers(current, proven, remembered)
        val alternatives = alternativeProfiles(guid)
        when (DnsTunnelGuardLogic.decide(
            consecutiveFailures = failures,
            rotationsLastHour = rotationTimes.size,
            hasAlternativeResolver = rotated.isNotEmpty() && rotated != current,
            hasAlternativeEngine = alternatives.isNotEmpty(),
        )) {
            DnsTunnelGuardAction.WAIT -> return
            DnsTunnelGuardAction.PAUSE -> {
                // Back off: require a fresh run of failures before retrying,
                // instead of re-proving engines on every check.
                mutableState.value = mutableState.value.copy(
                    consecutiveFailures = 0,
                    lastEvent = if (rotationTimes.size >= MAX_ROTATIONS_PER_HOUR) {
                        "rotation paused: too many rotations this hour"
                    } else {
                        "no proven alternative resolver or engine; run the proving scan"
                    },
                )
                return
            }
            DnsTunnelGuardAction.ROTATE_RESOLVER -> {
                val updated = DnsTunnelProfiles.withResolvers(profile, rotated) ?: run {
                    mutableState.value = mutableState.value.copy(
                        lastEvent = "rotated resolver set was invalid",
                    )
                    return
                }
                MmkvManager.encodeServerConfig(guid, updated)
                rotationTimes.addLast(now)
                mutableState.value = mutableState.value.copy(
                    consecutiveFailures = 0,
                    rotations = mutableState.value.rotations + 1,
                    lastEvent = "resolver rotated to ${rotated.first()}; restarting tunnel",
                )
                LogUtil.i(AppConfig.TAG, "DnsTunnelWatchdog: rotated resolver for guid=$guid")
                LauncherManager.restartService(context)
            }
            DnsTunnelGuardAction.SWITCH_ENGINE -> switchEngine(context, alternatives, rotationTimes, now)
        }
    }

    /** Other saved DNS tunnel profiles, different engine first. */
    private fun alternativeProfiles(currentGuid: String): List<Pair<String, com.v2ray.ang.dto.entities.ProfileItem>> {
        val currentEngine = MmkvManager.decodeServerConfig(currentGuid)
            ?.let { DnsTunnelEngine.ofProfile(it) }
        return MmkvManager.decodeAllServerList()
            .filter { it != currentGuid }
            .mapNotNull { guid ->
                val candidate = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
                if (DnsTunnelEngine.ofProfile(candidate) == null) return@mapNotNull null
                guid to candidate
            }
            .sortedByDescending { (_, candidate) ->
                DnsTunnelEngine.ofProfile(candidate) != currentEngine
            }
    }

    /**
     * Engine failover: each alternative is first proven on an isolated core
     * (real traffic, exit IP when available); only a proven one replaces the
     * live profile, so the connection never sleeps on an unproven guess.
     */
    private suspend fun switchEngine(
        context: Context,
        alternatives: List<Pair<String, com.v2ray.ang.dto.entities.ProfileItem>>,
        rotationTimes: ArrayDeque<Long>,
        now: Long,
    ) {
        for ((guid, candidate) in alternatives.take(4)) {
            val proof = runCatching { DnsTunnelRace.prove(context, candidate) }.getOrNull()
                ?: continue
            if (!proof.proven) continue
            MmkvManager.setSelectServer(guid)
            rotationTimes.addLast(now)
            mutableState.value = mutableState.value.copy(
                guid = guid,
                consecutiveFailures = 0,
                rotations = mutableState.value.rotations + 1,
                lastEvent = "engine switched to ${proof.engine.displayName}" +
                    (proof.exitIp?.let { " (exit $it)" } ?: "") + "; restarting tunnel",
            )
            LogUtil.i(AppConfig.TAG, "DnsTunnelWatchdog: switched engine to guid=$guid")
            LauncherManager.restartService(context)
            return
        }
        mutableState.value = mutableState.value.copy(
            consecutiveFailures = 0,
            lastEvent = "no alternative engine proved traffic; keeping current profile",
        )
    }
}
