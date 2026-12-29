package com.v2ray.ang.omni.engines

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TorBridgesEngineTest {

    private val obfs4 =
        "obfs4 192.0.2.10:443 0123456789ABCDEF0123456789ABCDEF01234567 cert=AAAA iat-mode=0"
    private val webtunnel =
        "webtunnel 192.0.2.11:443 0123456789ABCDEF0123456789ABCDEF01234567 url=https://bridge.example.test/path ver=0.0.1"
    private val snowflake =
        "snowflake 192.0.2.3:80 0123456789ABCDEF0123456789ABCDEF01234567 fingerprint=0123456789ABCDEF0123456789ABCDEF01234567 url=https://broker.example.test/ fronts=front.example.test ice=stun:stun.example.test:3478"

    @Test
    fun parsesEachTransportAndItsProbeTarget() {
        val parsedObfs4 = TorBridgesEngine.parseLine(obfs4)
        assertEquals("obfs4", parsedObfs4?.transport)
        assertEquals("192.0.2.10", parsedObfs4?.host)
        assertEquals(443, parsedObfs4?.port)

        val parsedWebtunnel = TorBridgesEngine.parseLine(webtunnel)
        assertEquals("webtunnel", parsedWebtunnel?.transport)
        assertEquals("bridge.example.test", parsedWebtunnel?.urlHost)

        val parsedSnowflake = TorBridgesEngine.parseLine(snowflake)
        assertEquals("snowflake", parsedSnowflake?.transport)
        assertEquals("front.example.test", parsedSnowflake?.front)
    }

    @Test
    fun refusesLinesTheCoreCouldNotUse() {
        assertNull(TorBridgesEngine.parseLine("obfs4 192.0.2.10:443 ABCDEF iat-mode=0"))
        assertNull(TorBridgesEngine.parseLine("webtunnel 192.0.2.11:443 ABCDEF"))
        assertNull(TorBridgesEngine.parseLine("snowflake 192.0.2.3:80 ABCDEF"))
        assertNull(TorBridgesEngine.parseLine("vanilla 192.0.2.12:9001 ABCDEF"))
        assertNull(TorBridgesEngine.parseLine("obfs4 not-an-address ABCDEF cert=AAAA"))
        assertNull(TorBridgesEngine.parseLine("# a comment"))
        assertNull(TorBridgesEngine.parseLine(""))
    }

    @Test
    fun bridgeKeywordAndDuplicatesAreHandled() {
        val bridges = TorBridgesEngine.parseLines("Bridge $obfs4\n$obfs4\n\n$webtunnel\n")
        assertEquals(2, bridges.size)
    }

    @Test
    fun moatRepliesAreReadInBothShapes() {
        val settings = """{"country":"ir","settings":[{"bridges":{"type":"obfs4","source":"bridgedb","bridge_strings":["$obfs4"]}}]}"""
        assertEquals(listOf(obfs4), TorBridgesEngine.parseMoatSettings(settings).map { it.line })

        val builtin = """{"obfs4":["$obfs4"],"snowflake":["$snowflake"]}"""
        assertEquals(
            setOf(obfs4, snowflake),
            TorBridgesEngine.parseMoatBuiltin(builtin).map { it.line }.toSet(),
        )

        assertTrue(TorBridgesEngine.parseMoatSettings("not json").isEmpty())
        assertTrue(TorBridgesEngine.parseMoatBuiltin("{}").isEmpty())
    }

    @Test
    fun pickLinesKeepsReachablePooledAndFrontedUnproven() {
        fun tested(line: String, kind: TorBridgesEngine.ProbeKind, latency: Long?) =
            TorBridgesEngine.Tested(
                bridge = TorBridgesEngine.parseLine(line)!!,
                kind = kind,
                latencyMs = latency,
                error = if (latency == null) "ConnectException" else null,
            )

        val deadObfs4 = obfs4.replace("192.0.2.10", "192.0.2.20")
        val picked = TorBridgesEngine.pickLines(
            listOf(
                tested(deadObfs4, TorBridgesEngine.ProbeKind.UNREACHABLE, null),
                tested(obfs4, TorBridgesEngine.ProbeKind.TCP_OPEN, 120L),
                tested(webtunnel, TorBridgesEngine.ProbeKind.TLS_OK, 90L),
                tested(snowflake, TorBridgesEngine.ProbeKind.UNREACHABLE, null),
            )
        )
        assertEquals(listOf(obfs4, webtunnel, snowflake), picked)
    }

}
