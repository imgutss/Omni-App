package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for AngConfigManager.applySubscriptionOverrides.
 */
class AngConfigManagerTest {

    private fun createProfile(): ProfileItem =
        ProfileItem.create(EConfigType.VLESS).apply {
            server = "188.114.97.3"
            serverPort = "443"
        }

    @Test
    fun test_applySubscriptionOverrides_replacesAddressAndPort() {
        val profile = createProfile()

        AngConfigManager.applySubscriptionOverrides(
            profile,
            SubscriptionItem(overrideAddress = "example.com", overridePort = 8443)
        )

        assertEquals("example.com", profile.server)
        assertEquals("8443", profile.serverPort)
    }

    @Test
    fun test_applySubscriptionOverrides_replacesOnlyTheConfiguredValue() {
        val addressOnly = createProfile()
        AngConfigManager.applySubscriptionOverrides(addressOnly, SubscriptionItem(overrideAddress = "example.com"))
        assertEquals("example.com", addressOnly.server)
        assertEquals("443", addressOnly.serverPort)

        val portOnly = createProfile()
        AngConfigManager.applySubscriptionOverrides(portOnly, SubscriptionItem(overridePort = 8443))
        assertEquals("188.114.97.3", portOnly.server)
        assertEquals("8443", portOnly.serverPort)
    }

    @Test
    fun test_applySubscriptionOverrides_keepsProfileWhenNothingIsConfigured() {
        val subItems = listOf(
            null,
            SubscriptionItem(),
            SubscriptionItem(overrideAddress = "   ", overridePort = 0),
            SubscriptionItem(overridePort = 70000),
        )

        for (subItem in subItems) {
            val profile = createProfile()

            AngConfigManager.applySubscriptionOverrides(profile, subItem)

            assertEquals("188.114.97.3", profile.server)
            assertEquals("443", profile.serverPort)
        }
    }

    @Test
    fun test_applySubscriptionOverrides_trimsAddress() {
        val profile = createProfile()

        AngConfigManager.applySubscriptionOverrides(profile, SubscriptionItem(overrideAddress = " example.com "))

        assertEquals("example.com", profile.server)
    }

    // «اتصال داخل Omni» import plan: the panel label names the group, and
    // re-importing the same URL reuses (and so re-updates/heals) its group
    // instead of the old batch importer's silent no-op on a duplicate.
    @Test
    fun test_subscriptionImportPlan_namesGroupFromPanelLabel() {
        val (reuse, name) = AngConfigManager.subscriptionImportPlan(
            existing = emptyList(),
            url = "https://panel.example/sub/abc",
            remarks = "همراه",
        )
        assertNull(reuse)
        assertEquals("همراه", name)
    }

    @Test
    fun test_subscriptionImportPlan_reusesExistingUrl() {
        val (reuse, name) = AngConfigManager.subscriptionImportPlan(
            existing = listOf("guid-1" to "https://panel.example/sub/abc"),
            url = " https://panel.example/sub/abc ",
            remarks = "همراه",
        )
        assertEquals("guid-1", reuse)
        assertEquals("همراه", name)
    }

    @Test
    fun test_subscriptionImportPlan_fallsBackToFragmentThenGeneric() {
        assertEquals(
            "mine",
            AngConfigManager.subscriptionImportPlan(
                emptyList(), "https://panel.example/sub/abc#mine", " ",
            ).second,
        )
        assertEquals(
            "import sub",
            AngConfigManager.subscriptionImportPlan(
                emptyList(), "https://panel.example/sub/abc", "",
            ).second,
        )
    }

    // «اتصال داخل Omni» with the panel's own configs: stored configs are
    // the whole import — the sub is never fetched from inside the app,
    // which is the fetch that failed on the phone and emptied the group.
    private val panelCache = SubscriptionCache(
        "guid-1",
        SubscriptionItem(remarks = "Guts", url = "https://panel.example/s/abc"),
    )

    @Test
    fun test_importWithConfigs_storedConfigsSkipTheFetch() {
        var fetches = 0
        var storedInto: Pair<String, List<String>>? = null
        val result = AngConfigManager.importSubscriptionWithConfigs(
            url = "https://panel.example/s/abc",
            label = "Guts",
            configs = listOf(
                " vless://uuid@1.2.3.4:443#one ",
                "",
                "trojan://pw@5.6.7.8:443#two",
                "vless://uuid@1.2.3.4:443#one",
            ),
            ensureGroup = { _, _ -> panelCache to true },
            storeDirect = { cache, configs ->
                storedInto = cache.guid to configs
                configs.size
            },
            fetch = { fetches++; 99 },
        )
        assertTrue(result.success)
        assertEquals("guid-1", result.subscriptionId)
        assertEquals(2, result.configCount)
        assertTrue(result.created)
        assertEquals(0, fetches)
        // Trimmed, blanks dropped, duplicates dropped, order kept.
        assertEquals(
            "guid-1" to listOf("vless://uuid@1.2.3.4:443#one", "trojan://pw@5.6.7.8:443#two"),
            storedInto,
        )
    }

    @Test
    fun test_importWithConfigs_emptyConfigsFetchTheSub() {
        var stores = 0
        var fetches = 0
        val result = AngConfigManager.importSubscriptionWithConfigs(
            url = "https://panel.example/s/abc",
            label = "Guts",
            configs = emptyList(),
            ensureGroup = { _, _ -> panelCache to false },
            storeDirect = { _, _ -> stores++; 0 },
            fetch = { fetches++; 3 },
        )
        assertTrue(result.success)
        assertEquals(3, result.configCount)
        assertFalse(result.created)
        assertEquals(0, stores)
        assertEquals(1, fetches)
    }

    @Test
    fun test_importWithConfigs_unparseableConfigsFallBackToFetchWithRetry() {
        var fetches = 0
        val result = AngConfigManager.importSubscriptionWithConfigs(
            url = "https://panel.example/s/abc",
            label = "Guts",
            configs = listOf("not-a-config"),
            ensureGroup = { _, _ -> panelCache to false },
            storeDirect = { _, _ -> 0 },
            fetch = { if (++fetches == 1) 0 else 2 },
        )
        assertTrue(result.success)
        assertEquals(2, result.configCount)
        assertEquals(2, fetches)
    }

    @Test
    fun test_importWithConfigs_nothingStoredIsNotSuccess() {
        val result = AngConfigManager.importSubscriptionWithConfigs(
            url = "https://panel.example/s/abc",
            label = "Guts",
            configs = listOf("not-a-config"),
            ensureGroup = { _, _ -> panelCache to true },
            storeDirect = { _, _ -> 0 },
            fetch = { 0 },
        )
        assertFalse(result.success)
        assertEquals("guid-1", result.subscriptionId)
        assertEquals(0, result.configCount)
    }

    @Test
    fun test_importWithConfigs_refusedGroupStoresAndFetchesNothing() {
        var stores = 0
        var fetches = 0
        val result = AngConfigManager.importSubscriptionWithConfigs(
            url = "https://panel.example/s/abc",
            label = "Guts",
            configs = listOf("vless://uuid@1.2.3.4:443#one"),
            ensureGroup = { _, _ -> null },
            storeDirect = { _, _ -> stores++; 1 },
            fetch = { fetches++; 1 },
        )
        assertFalse(result.success)
        assertEquals("", result.subscriptionId)
        assertEquals(0, stores)
        assertEquals(0, fetches)
    }
}
