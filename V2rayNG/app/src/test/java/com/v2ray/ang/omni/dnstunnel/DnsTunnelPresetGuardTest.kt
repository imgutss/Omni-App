package com.v2ray.ang.omni.dnstunnel

import com.v2ray.ang.dto.entities.ProfileItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class DnsTunnelPresetGuardTest {

    private val noiseKey = "a".repeat(64)

    private fun build(engine: DnsTunnelEngine, key: String = noiseKey): ProfileItem =
        DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(engine, "t.example.com", key, resolvers = listOf("1.1.1.1")),
        )!!

    @Test
    fun `presets apply to every engine and keep domain key and resolvers`() {
        for (engine in DnsTunnelEngine.entries) {
            val key = if (engine.isMasterFamily) "shared-secret" else noiseKey
            val base = build(engine, key)
            for (preset in DnsTunnelPreset.entries) {
                val applied = DnsTunnelPresets.apply(base, preset)
                assertNotNull(applied, "${engine.displayName} $preset")
                assertEquals(
                    DnsTunnelProfiles.domainOf(base),
                    DnsTunnelProfiles.domainOf(applied!!),
                    "${engine.displayName} $preset domain",
                )
                assertEquals(
                    DnsTunnelProfiles.resolversOf(base),
                    DnsTunnelProfiles.resolversOf(applied),
                    "${engine.displayName} $preset resolvers",
                )
                assertNull(DnsTunnelProfiles.validate(applied))
            }
        }
    }

    @Test
    fun `iran preset writes real engine knobs`() {
        val noiz = DnsTunnelPresets.apply(build(DnsTunnelEngine.NOIZDNS), DnsTunnelPreset.IRAN)!!
        assertTrue(noiz.dnsttStealth == true)
        assertEquals(140, noiz.dnsttMaxPayload)

        val soar = DnsTunnelPresets.apply(build(DnsTunnelEngine.SOAR), DnsTunnelPreset.IRAN)!!
        assertTrue(soar.soarSettings!!.contains("\"country\":\"IR\""))
        assertTrue(soar.soarSettings!!.contains("\"discovery\":true"))

        val cotten = DnsTunnelPresets.apply(
            build(DnsTunnelEngine.COTTENDNS, "secret"), DnsTunnelPreset.IRAN,
        )!!
        assertTrue(cotten.masterDnsConfig!!.contains("RESOLVER_DISCOVERY_COUNTRY = \"IR\""))

        val master = DnsTunnelPresets.apply(
            build(DnsTunnelEngine.MASTERDNS, "secret"), DnsTunnelPreset.SPEED,
        )!!
        assertEquals(
            "3",
            DnsTunnelProfiles.masterDocumentField(
                master.masterDnsConfig.orEmpty(), "PACKET_DUPLICATION_COUNT",
            ),
        )
    }

    @Test
    fun `preset preserves unrelated existing settings`() {
        val base = build(DnsTunnelEngine.MASTERDNS, "secret")
        base.masterDnsConfig = base.masterDnsConfig!!.replace(
            "\"PROTOCOL_TYPE\":\"SOCKS5\"",
            "\"PROTOCOL_TYPE\":\"SOCKS5\",\"MY_CUSTOM\":42",
        )
        val applied = DnsTunnelPresets.apply(base, DnsTunnelPreset.SURVIVAL)!!
        assertTrue(applied.masterDnsConfig!!.contains("\"MY_CUSTOM\":42"))
        assertTrue(applied.masterDnsConfig!!.contains("\"ENCRYPTION_KEY\":\"secret\""))
    }

    @Test
    fun `guard waits rotates switches then pauses`() {
        assertEquals(
            DnsTunnelGuardAction.WAIT,
            DnsTunnelGuardLogic.decide(2, 0, hasAlternativeResolver = true, hasAlternativeEngine = true),
        )
        assertEquals(
            DnsTunnelGuardAction.ROTATE_RESOLVER,
            DnsTunnelGuardLogic.decide(3, 0, hasAlternativeResolver = true, hasAlternativeEngine = true),
        )
        assertEquals(
            DnsTunnelGuardAction.SWITCH_ENGINE,
            DnsTunnelGuardLogic.decide(3, 0, hasAlternativeResolver = false, hasAlternativeEngine = true),
        )
        assertEquals(
            DnsTunnelGuardAction.PAUSE,
            DnsTunnelGuardLogic.decide(3, 6, hasAlternativeResolver = true, hasAlternativeEngine = true),
        )
        assertEquals(
            DnsTunnelGuardAction.PAUSE,
            DnsTunnelGuardLogic.decide(9, 0, hasAlternativeResolver = false, hasAlternativeEngine = false),
        )
    }

    @Test
    fun `rotation puts proven resolvers first and dead head last`() {
        val rotated = DnsTunnelGuardLogic.rotatedResolvers(
            current = listOf("dead", "old"),
            proven = listOf("proven1", "proven2"),
            remembered = listOf("healthy"),
        )
        assertEquals(listOf("proven1", "proven2", "healthy", "dead", "old"), rotated)

        val onlyDead = DnsTunnelGuardLogic.rotatedResolvers(
            current = listOf("dead", "old"),
            proven = emptyList(),
            remembered = emptyList(),
        )
        assertEquals(listOf("old", "dead"), onlyDead)
    }

    @Test
    fun `prover selects only proven resolvers exit proof first`() {
        val base = build(DnsTunnelEngine.NOIZDNS)
        fun result(resolver: String, proven: Boolean, exitIp: String?, median: Long?) =
            DnsTunnelRaceResult(
                profile = base,
                engine = DnsTunnelEngine.NOIZDNS,
                resolvers = listOf(resolver),
                proven = proven,
                exitIp = exitIp,
                medianMs = median,
            )
        val results = listOf(
            result("dns-only", proven = false, exitIp = null, median = 5),
            result("fast-no-exit", proven = true, exitIp = null, median = 50),
            result("exit-proven", proven = true, exitIp = "203.0.113.7", median = 900),
        )
        assertEquals(
            listOf("exit-proven", "fast-no-exit"),
            DnsTunnelProver.provenEndpoints(results),
        )
    }

    @Test
    fun `single resolver candidates isolate each resolver`() {
        val base = build(DnsTunnelEngine.NOIZDNS)
        val candidates = DnsTunnelProver.singleResolverCandidates(
            base, listOf("1.1.1.1", "8.8.8.8", "1.1.1.1", " "),
        )
        assertEquals(2, candidates.size)
        assertEquals(listOf("1.1.1.1"), DnsTunnelProfiles.resolversOf(candidates[0]))
        assertEquals(listOf("8.8.8.8"), DnsTunnelProfiles.resolversOf(candidates[1]))
    }

    @Test
    fun `parseLink accepts every original dns link shape`() {
        val slipFields = MutableList(62) { "" }.also {
            it[0] = "29"; it[1] = "sayedns"; it[2] = "slip"; it[3] = "ns.example"
            it[4] = "1.1.1.1:53:0"; it[11] = noiseKey; it[22] = "udp"
        }
        val slip = "slipnet://" + Base64.getEncoder().encodeToString(
            slipFields.joinToString("|").toByteArray(StandardCharsets.UTF_8),
        )
        assertEquals(
            DnsTunnelEngine.NOIZDNS,
            DnsTunnelEngine.ofProfile(DnsTunnelProfiles.parseLink(slip)!!),
        )

        val masterDoc = """{"DOMAINS":["m.example"],"DATA_ENCRYPTION_METHOD":1,"ENCRYPTION_KEY":"k"}"""
        val storm = "stormdns://" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(masterDoc.toByteArray(StandardCharsets.UTF_8))
        assertEquals(
            DnsTunnelEngine.MASTERDNS,
            DnsTunnelEngine.ofProfile(DnsTunnelProfiles.parseLink(storm)!!),
        )
        assertNull(DnsTunnelProfiles.parseLink("https://example.com/not-a-tunnel"))
    }
}
