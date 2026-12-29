package com.v2ray.ang.omni.dnstunnel

import android.content.Context
import com.v2ray.ang.dto.entities.ProfileItem

/**
 * Server-proving resolver scanner.
 *
 * Ordinary discovery only proves a resolver answers DNS. That is not enough:
 * a resolver can answer example.com all day while dropping, hijacking or
 * rate-limiting the tunnel's own queries, so the tunnel never reaches its
 * server. This scanner therefore proves each candidate resolver *alone*
 * against the real profile: the actual engine starts on an isolated core
 * with only that resolver, and the resolver counts as proven only when real
 * HTTP traffic returns through the tunnel (exit IP recorded when the echo
 * check also answers). Only proven resolvers are selected or remembered.
 */
object DnsTunnelProver {

    /** One candidate profile per resolver, so proof is per-resolver, not pooled. */
    fun singleResolverCandidates(
        base: ProfileItem,
        resolvers: List<String>,
        maxCandidates: Int = 12,
    ): List<ProfileItem> = resolvers
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(maxCandidates)
        .mapNotNull { resolver -> DnsTunnelProfiles.withResolvers(base, listOf(resolver)) }

    /**
     * Proven results only, exit-IP proof first, then fastest. A resolver that
     * merely answered DNS never appears here.
     */
    fun selectProven(results: List<DnsTunnelRaceResult>): List<DnsTunnelRaceResult> =
        DnsTunnelRace.sortResults(results.filter { it.proven })

    /** Best proven resolver set for [base]: proven endpoints, best first. */
    fun provenEndpoints(results: List<DnsTunnelRaceResult>): List<String> =
        selectProven(results).flatMap { it.resolvers }.distinct()

    /**
     * Proves [resolvers] against [base] one by one and remembers the proven
     * ones for this network+engine+domain. Returns every result (proven and
     * failed) so the page can show honest per-resolver outcomes.
     */
    suspend fun proveResolvers(
        context: Context,
        base: ProfileItem,
        resolvers: List<String>,
        onResult: (DnsTunnelRaceResult) -> Unit = {},
    ): List<DnsTunnelRaceResult> {
        val engine = DnsTunnelEngine.ofProfile(base) ?: return emptyList()
        val candidates = singleResolverCandidates(base, resolvers)
        if (candidates.isEmpty()) return emptyList()
        val results = DnsTunnelRace.race(context, candidates, onResult = onResult)
        val proven = selectProven(results)
        if (proven.isNotEmpty()) {
            DnsResolverDiscovery.rememberProven(
                context,
                engine.id,
                DnsTunnelProfiles.domainOf(base),
                proven.flatMap { result -> result.resolvers.map { it to result.exitIp } },
            )
        }
        return results
    }
}
