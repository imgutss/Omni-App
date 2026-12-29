package com.v2ray.ang.omni

import com.v2ray.ang.enums.EConfigType

/**
 * Omni Auto (item 9): the pure decision half of "test every engine at once, connect the fastest,
 * fall over to the next one when it drops".
 *
 * The Activity owns the side effects (the real-ping test service, starting/stopping the daemon,
 * the health watcher); everything that only decides lives here so it can be tested without a
 * phone, a daemon, or a network.
 */

enum class OmniAutoCandidateState { UNTESTED, TESTING, OK, FAILED }

/** One thing Auto can connect: a user profile, an Aether profile, or the Firefox account row. */
data class OmniAutoCandidate(
    val guid: String,
    val name: String,
    /** Human engine label shown in the list: "Aether", "Firefox", "VLESS", … */
    val engine: String,
    val state: OmniAutoCandidateState = OmniAutoCandidateState.UNTESTED,
    /** Real-ping delay from the test service; null until measured, -1 when it did not answer. */
    val delayMs: Long? = null,
    val jitterMs: Long = 0L,
) {
    val usable: Boolean get() = state == OmniAutoCandidateState.OK && (delayMs ?: -1L) > 0L
}

object OmniAutoLogic {

    /** How a candidate is labelled: the account row and Aether are engines, the rest are protocols. */
    fun engineLabel(configType: EConfigType, isFirefoxRow: Boolean): String = when {
        isFirefoxRow -> "Firefox"
        configType == EConfigType.AETHER -> "Aether"
        else -> configType.name
    }

    /**
     * The order Auto tries candidates in: measured-and-answering first, fastest first (jitter
     * breaks a tie, then name so the order is stable), then not-yet-measured, then failed.
     * A candidate that measured 0 ms is "untested" in this app's convention, never the fastest.
     */
    fun rank(candidates: List<OmniAutoCandidate>): List<OmniAutoCandidate> =
        candidates.sortedWith(
            compareBy<OmniAutoCandidate> { tier(it) }
                .thenBy { if (it.usable) it.delayMs else Long.MAX_VALUE }
                .thenBy { it.jitterMs }
                .thenBy { it.name.lowercase() }
        )

    private fun tier(candidate: OmniAutoCandidate): Int = when {
        candidate.usable -> 0
        candidate.state == OmniAutoCandidateState.FAILED -> 2
        else -> 1
    }

    /** The fastest measured candidate, or null when nothing answered. */
    fun fastest(candidates: List<OmniAutoCandidate>): OmniAutoCandidate? =
        rank(candidates).firstOrNull { it.usable }

    /**
     * The next candidate to fall over to: the fastest usable one that has not already been tried
     * in this Auto session. Null means the bench is empty and Auto must say so, not loop forever
     * over the same dead rows.
     */
    fun nextAfter(candidates: List<OmniAutoCandidate>, triedGuids: Set<String>): OmniAutoCandidate? =
        rank(candidates).firstOrNull { it.usable && it.guid !in triedGuids }

    /** Applies one streamed test result. A non-positive delay is a failure, not a fast link. */
    fun withResult(
        candidates: List<OmniAutoCandidate>,
        guid: String,
        delayMs: Long,
        jitterMs: Long,
    ): List<OmniAutoCandidate> = candidates.map { candidate ->
        if (candidate.guid != guid) {
            candidate
        } else if (delayMs > 0L) {
            candidate.copy(state = OmniAutoCandidateState.OK, delayMs = delayMs, jitterMs = jitterMs)
        } else {
            candidate.copy(state = OmniAutoCandidateState.FAILED, delayMs = delayMs, jitterMs = jitterMs)
        }
    }

    /**
     * Whether the health watcher should declare the current connection dead. One missed probe is
     * a hiccup (a radio waking up, a captive portal blink); [threshold] in a row is a drop.
     */
    fun shouldFailOver(consecutiveFailures: Int, threshold: Int = FAILOVER_THRESHOLD): Boolean =
        consecutiveFailures >= threshold

    const val FAILOVER_THRESHOLD = 2

    /** How often the connected candidate is probed while Auto is watching it. */
    const val HEALTH_INTERVAL_MS = 20_000L

    /** How long one connect attempt may take before Auto moves to the next candidate. */
    const val CONNECT_TIMEOUT_MS = 45_000L

    /** How long a full round of real-ping tests may run before the results so far are used. */
    const val TEST_TIMEOUT_MS = 180_000L
}
