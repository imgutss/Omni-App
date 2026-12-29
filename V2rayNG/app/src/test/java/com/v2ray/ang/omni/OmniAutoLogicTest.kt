package com.v2ray.ang.omni

import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OmniAutoLogicTest {

    private fun candidate(
        guid: String,
        state: OmniAutoCandidateState,
        delayMs: Long?,
        jitterMs: Long = 0L,
    ) = OmniAutoCandidate(guid, guid, "VLESS", state, delayMs, jitterMs)

    @Test
    fun fastestIsTheLowestMeasuredDelayAndZeroIsNotFast() {
        val candidates = listOf(
            candidate("slow", OmniAutoCandidateState.OK, 300L),
            candidate("fast", OmniAutoCandidateState.OK, 80L),
            candidate("untested-zero", OmniAutoCandidateState.OK, 0L),
            candidate("dead", OmniAutoCandidateState.FAILED, -1L),
        )
        assertEquals("fast", OmniAutoLogic.fastest(candidates)?.guid)
        assertEquals(
            listOf("fast", "slow", "untested-zero", "dead"),
            OmniAutoLogic.rank(candidates).map { it.guid },
        )
    }

    @Test
    fun failoverSkipsTriedAndFailedCandidates() {
        val candidates = listOf(
            candidate("a", OmniAutoCandidateState.OK, 50L),
            candidate("b", OmniAutoCandidateState.OK, 90L),
            candidate("c", OmniAutoCandidateState.FAILED, -1L),
        )
        assertEquals("b", OmniAutoLogic.nextAfter(candidates, setOf("a"))?.guid)
        assertNull(OmniAutoLogic.nextAfter(candidates, setOf("a", "b")))
    }

    @Test
    fun nonPositiveResultIsAFailure() {
        val start = listOf(candidate("a", OmniAutoCandidateState.TESTING, null))
        val failed = OmniAutoLogic.withResult(start, "a", -1L, 0L)
        assertEquals(OmniAutoCandidateState.FAILED, failed.single().state)
        val ok = OmniAutoLogic.withResult(start, "a", 42L, 3L)
        assertEquals(OmniAutoCandidateState.OK, ok.single().state)
        assertEquals(42L, ok.single().delayMs)
    }

    @Test
    fun oneMissedProbeIsNotADrop() {
        assertFalse(OmniAutoLogic.shouldFailOver(1))
        assertTrue(OmniAutoLogic.shouldFailOver(2))
    }

    @Test
    fun engineLabelsNameAetherAndFirefox() {
        assertEquals("Aether", OmniAutoLogic.engineLabel(EConfigType.AETHER, isFirefoxRow = false))
        assertEquals("Firefox", OmniAutoLogic.engineLabel(EConfigType.SOCKS, isFirefoxRow = true))
        assertEquals("VLESS", OmniAutoLogic.engineLabel(EConfigType.VLESS, isFirefoxRow = false))
    }
}
