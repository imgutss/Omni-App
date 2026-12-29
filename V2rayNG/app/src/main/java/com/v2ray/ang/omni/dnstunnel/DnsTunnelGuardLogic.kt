package com.v2ray.ang.omni.dnstunnel

/** What the live watchdog should do after a failed traffic probe. */
enum class DnsTunnelGuardAction {
    /** Not enough consecutive failures yet; keep watching. */
    WAIT,

    /** Rotate to a different resolver set on the same profile. */
    ROTATE_RESOLVER,

    /** Resolver rotation is exhausted; try another saved engine/profile. */
    SWITCH_ENGINE,

    /** Rotation budget spent; stop churning and report. */
    PAUSE,
}

/**
 * Pure decision logic for the live guard, kept Android-free for unit tests.
 * The guard never declares a switch successful by itself: a candidate engine
 * is pre-proven on an isolated core before the live profile changes, and the
 * next watchdog probe through the live tunnel is the final proof.
 */
object DnsTunnelGuardLogic {
    const val FAILURES_BEFORE_ROTATE = 3
    const val MAX_ROTATIONS_PER_HOUR = 6

    fun decide(
        consecutiveFailures: Int,
        rotationsLastHour: Int,
        hasAlternativeResolver: Boolean,
        hasAlternativeEngine: Boolean,
    ): DnsTunnelGuardAction = when {
        consecutiveFailures < FAILURES_BEFORE_ROTATE -> DnsTunnelGuardAction.WAIT
        rotationsLastHour >= MAX_ROTATIONS_PER_HOUR -> DnsTunnelGuardAction.PAUSE
        hasAlternativeResolver -> DnsTunnelGuardAction.ROTATE_RESOLVER
        hasAlternativeEngine -> DnsTunnelGuardAction.SWITCH_ENGINE
        else -> DnsTunnelGuardAction.PAUSE
    }

    /**
     * Resolver rotation order: proven-against-this-server endpoints first,
     * then remembered healthy ones, current ones last, with the dead head
     * moved to the back so it stops being tried first.
     */
    fun rotatedResolvers(
        current: List<String>,
        proven: List<String>,
        remembered: List<String>,
    ): List<String> {
        val merged = (proven + remembered + current).distinct()
        if (merged.size <= 1) return merged
        return if (merged.first() == current.firstOrNull()) {
            merged.drop(1) + merged.first()
        } else {
            merged
        }
    }
}
