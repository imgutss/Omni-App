package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class CoreNativeManagerTest {

    @Test
    fun slashForkBannerIsRebuiltFromVersionsOnly() {
        val shown = CoreNativeManager.sanitizeLibVersion("patterniha/Xray-core v26.12.22, Lib v40")
        assertEquals("Lib v40, Xray-core v26.12.22", shown)
        assertFalse(shown.contains("patterniha", ignoreCase = true))
    }

    @Test
    fun otherBannerShapesLoseTheForkNameToo() {
        assertEquals(
            "Lib v40, Xray-core v26.12.22",
            CoreNativeManager.sanitizeLibVersion("Lib v40, patterniha/Xray-core v26.12.22"),
        )
        assertEquals(
            "Lib v40, Xray-core v26.12.22",
            CoreNativeManager.sanitizeLibVersion("patterniha Xray-core v26.12.22 (Lib v40)"),
        )
        assertEquals("Xray-core v26.12.22", CoreNativeManager.sanitizeLibVersion("patterniha/Xray-core v26.12.22"))
        assertEquals("Lib v40", CoreNativeManager.sanitizeLibVersion("Lib v40"))
    }

    @Test
    fun unversionedBannerStillDropsSlashPrefix() {
        val shown = CoreNativeManager.sanitizeLibVersion("patterniha/Xray-core custom build")
        assertFalse(shown.contains("patterniha", ignoreCase = true))
        assertEquals("Xray-core custom build", shown)
        assertEquals("Unknown", CoreNativeManager.sanitizeLibVersion("  "))
    }
}
