package com.v2ray.ang.omni.dnstunnel

import android.content.Context
import com.v2ray.ang.core.DnsttCore
import com.v2ray.ang.core.DnsttCoreManager
import com.v2ray.ang.core.DnsttDelayTester
import com.v2ray.ang.core.MasterDnsCore
import com.v2ray.ang.core.MasterDnsCoreManager
import com.v2ray.ang.core.MasterDnsDelayTester
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.omni.dns.OmniDirectSocksLab
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Outcome of one racer. [proven] means real HTTP traffic came back through
 * this exact engine + resolver set — a bound local port alone never counts.
 */
data class DnsTunnelRaceResult(
    val profile: ProfileItem,
    val engine: DnsTunnelEngine,
    val resolvers: List<String>,
    val proven: Boolean,
    /** Exit IP observed through this racer; null when the echo check failed. */
    val exitIp: String? = null,
    val medianMs: Long? = null,
    val httpStatus: Int? = null,
    val error: String? = null,
)

/**
 * Layer 3: race engine/resolver combinations on isolated native cores and
 * pick the fastest one that proves traffic. Racers run at most
 * [MAX_PARALLEL] at a time so a phone on a censored network is not flooded,
 * and the foreground VPN session is never reused or stopped by a race.
 *
 * Note: isolated test cores are not socket-protected, so racing while the
 * VPN is up measures the path through the current tunnel. The page warns
 * about that instead of hiding it.
 */
object DnsTunnelRace {
    private const val MAX_PARALLEL = 3
    const val PROOF_URL = "http://www.gstatic.com/generate_204"

    suspend fun race(
        context: Context,
        candidates: List<ProfileItem>,
        proofUrl: String = PROOF_URL,
        onResult: (DnsTunnelRaceResult) -> Unit = {},
    ): List<DnsTunnelRaceResult> = coroutineScope {
        val gate = Semaphore(MAX_PARALLEL)
        val reserved = mutableSetOf<Int>()
        fun reservePorts(build: (Int) -> List<Int>): Pair<Int, List<Int>>? = synchronized(reserved) {
            repeat(64) {
                val port = runCatching { Utils.findRandomFreePort() }.getOrNull() ?: return@repeat
                val ports = runCatching { build(port) }.getOrNull() ?: return@repeat
                if (ports.isNotEmpty() && ports.none { it in reserved } &&
                    ports.all { DnsttCoreManager.portFree(it) }
                ) {
                    reserved.addAll(ports)
                    return port to ports
                }
            }
            null
        }
        fun release(ports: List<Int>) = synchronized(reserved) { reserved.removeAll(ports.toSet()) }

        val jobs = candidates.map { candidate ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val result = runCatching {
                        raceOne(context, candidate, proofUrl, ::reservePorts, ::release)
                    }.getOrElse { error ->
                        if (error is CancellationException) throw error
                        failed(candidate, error.message ?: error.javaClass.simpleName)
                    }
                    onResult(result)
                    result
                }
            }
        }
        sortResults(jobs.awaitAll())
    }

    /** Proven first (exit-IP proof ahead), then fastest proven median. */
    fun sortResults(results: List<DnsTunnelRaceResult>): List<DnsTunnelRaceResult> = results.sortedWith(
        compareByDescending<DnsTunnelRaceResult> { it.proven }
            .thenByDescending { it.exitIp != null }
            .thenBy { it.medianMs ?: Long.MAX_VALUE }
            .thenBy { it.engine.displayName },
    )

    private suspend fun raceOne(
        context: Context,
        candidate: ProfileItem,
        proofUrl: String,
        reservePorts: ((Int) -> List<Int>) -> Pair<Int, List<Int>>?,
        release: (List<Int>) -> Unit,
    ): DnsTunnelRaceResult {
        val engine = DnsTunnelEngine.ofProfile(candidate)
            ?: return failed(candidate, "not a DNS tunnel profile")
        if (DnsTunnelProfiles.socksNeedsAuth(candidate)) {
            return failed(candidate, "SOCKS auth is set; the proof probe cannot sign in")
        }
        return when (candidate.configType) {
            EConfigType.DNSTT -> {
                val allocated = reservePorts { port -> DnsttCore.of(candidate, port).sessionPorts }
                    ?: return failed(candidate, "no free loopback port")
                try {
                    val core = DnsttCore.of(candidate, allocated.first)
                    if (!DnsttCoreManager.isSupported(context, core.engine)) {
                        return failed(candidate, "native core unavailable on this device")
                    }
                    val startup = if (core.ssh == null) {
                        DnsttDelayTester.STARTUP_BUDGET_MS
                    } else {
                        DnsttDelayTester.SSH_STARTUP_BUDGET_MS
                    }
                    val ping = DnsttDelayTester.withIsolatedCore(context, core, startup) {
                        OmniDirectSocksLab().ping(core.port, proofUrl, samples = 3, warmup = 1, timeoutMs = 20_000L)
                    } ?: return failed(candidate, "tunnel did not become ready")
                    val proven = ping.stats.succeeded > 0
                    val exitIp = if (proven) OmniDirectSocksLab().exitIp(core.port) else null
                    result(candidate, engine, ping.stats.medianMs, ping.lastHttpStatus, ping.error, proven, exitIp)
                } finally {
                    release(allocated.second)
                }
            }
            EConfigType.MASTERDNS -> {
                val allocated = reservePorts { port -> listOf(MasterDnsCore.of(candidate, port).port) }
                    ?: return failed(candidate, "no free loopback port")
                try {
                    val core = MasterDnsCore.of(candidate, allocated.first)
                    if (!MasterDnsCoreManager.isSupported(context, core.engine)) {
                        return failed(candidate, "native core unavailable on this device")
                    }
                    val ping = MasterDnsDelayTester.withIsolatedCore(context, core) {
                        OmniDirectSocksLab().ping(core.port, proofUrl, samples = 3, warmup = 1, timeoutMs = 20_000L)
                    } ?: return failed(candidate, "tunnel did not become ready")
                    val proven = ping.stats.succeeded > 0
                    val exitIp = if (proven) OmniDirectSocksLab().exitIp(core.port) else null
                    result(candidate, engine, ping.stats.medianMs, ping.lastHttpStatus, ping.error, proven, exitIp)
                } finally {
                    release(allocated.second)
                }
            }
            else -> failed(candidate, "not a DNS tunnel profile")
        }
    }

    private fun result(
        profile: ProfileItem,
        engine: DnsTunnelEngine,
        medianMs: Long?,
        httpStatus: Int?,
        error: String?,
        proven: Boolean,
        exitIp: String? = null,
    ) = DnsTunnelRaceResult(
        profile = profile,
        engine = engine,
        resolvers = DnsTunnelProfiles.resolversOf(profile),
        proven = proven,
        exitIp = exitIp,
        medianMs = medianMs,
        httpStatus = httpStatus,
        error = if (proven) null else error ?: "no HTTP response through the tunnel",
    )

    private fun failed(profile: ProfileItem, error: String): DnsTunnelRaceResult {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: DnsTunnelEngine.DNSTT_OFFICIAL
        return DnsTunnelRaceResult(
            profile = profile,
            engine = engine,
            resolvers = DnsTunnelProfiles.resolversOf(profile),
            proven = false,
            error = error,
        )
    }

    /**
     * Builds race candidates: every engine the user filled in, each with the
     * top healthy resolvers (multi-resolver engines get the whole pool,
     * single-resolver engines race per resolver, capped).
     */
    fun candidates(
        bases: List<ProfileItem>,
        healthyResolvers: List<String>,
        maxPerEngine: Int = 3,
    ): List<ProfileItem> {
        if (healthyResolvers.isEmpty()) return bases
        return bases.flatMap { base ->
            val engine = DnsTunnelEngine.ofProfile(base) ?: return@flatMap emptyList()
            when {
                engine.isMasterFamily || engine.multiResolver ->
                    listOfNotNull(DnsTunnelProfiles.withResolvers(base, healthyResolvers.take(8)))
                else -> healthyResolvers.take(maxPerEngine).mapNotNull {
                    DnsTunnelProfiles.withResolvers(base, listOf(it))
                }
            }
        }
    }

    /** One bounded proof run for a single profile (connect verification). */
    suspend fun prove(context: Context, profile: ProfileItem): DnsTunnelRaceResult =
        withContext(Dispatchers.IO) { race(context, listOf(profile)).first() }
}
