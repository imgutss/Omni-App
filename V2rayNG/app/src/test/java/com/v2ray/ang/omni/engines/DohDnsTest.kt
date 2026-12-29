package com.v2ray.ang.omni.engines

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DohDnsTest {

    @Test
    fun parsesARecordsInAnswerOrderWithTtl() {
        val parsed = DohDns.parseDohJson(
            """
            {"Status":0,"TC":false,"RD":true,"RA":true,
             "Question":[{"name":"api2.sec-tunnel.com.","type":1}],
             "Answer":[
               {"name":"api2.sec-tunnel.com.","type":5,"TTL":300,"data":"edge.example.net."},
               {"name":"edge.example.net.","type":1,"TTL":60,"data":"192.0.2.10"},
               {"name":"edge.example.net.","type":1,"TTL":60,"data":"192.0.2.11"},
               {"name":"edge.example.net.","type":28,"TTL":60,"data":"2001:db8::1"}
             ]}
            """.trimIndent(),
        )
        assertEquals(listOf("192.0.2.10", "192.0.2.11"), parsed.map { it.address })
        assertEquals(60L, parsed.first().ttlSeconds)
    }

    @Test
    fun nonZeroDnsStatusYieldsNoAnswers() {
        assertTrue(DohDns.parseDohJson("""{"Status":3}""").isEmpty())
        assertTrue(DohDns.parseDohJson("""{"Status":2,"Answer":[]}""").isEmpty())
    }

    @Test
    fun malformedAnswersAreDroppedNotInvented() {
        assertTrue(DohDns.parseDohJson("not json").isEmpty())
        assertTrue(DohDns.parseDohJson("""{"Answer":[]}""").isEmpty())
        val parsed = DohDns.parseDohJson(
            """{"Status":0,"Answer":[
                 {"name":"x.","type":1,"TTL":30,"data":"999.1.1.1"},
                 {"name":"x.","type":1,"TTL":30,"data":"192.0.2.1"},
                 {"name":"x.","type":1,"TTL":30,"data":"192.0.2.1"}
               ]}""",
        )
        assertEquals(listOf("192.0.2.1"), parsed.map { it.address })
    }

    @Test
    fun ipLiteralAcceptsOnlyRealLiterals() {
        assertNotNull(DohDns.ipLiteral("1.1.1.1"))
        assertNotNull(DohDns.ipLiteral("2001:db8::1"))
        assertNull(DohDns.ipLiteral("api2.sec-tunnel.com"))
        assertNull(DohDns.ipLiteral("999.1.1.1"))
        assertNull(DohDns.ipLiteral("01.2.3.4"))
        assertNull(DohDns.ipLiteral(""))
    }

    @Test
    fun lessKnownProvidersRideBehindTheFamousOnes() {
        assertTrue(DohDns.providers.size > 7)
        assertTrue(DohDns.providers.any { it.contains("adguard") })
        assertTrue(DohDns.providers.any { it.contains("libredns") })
        assertTrue(DohDns.providers.any { it.contains("dns.sb") })
        assertTrue(DohDns.providers.any { it.contains("alidns") })
        // IP-literal providers still lead: they need no DNS of their own.
        assertTrue(DohDns.providers.first().startsWith("https://1.1.1.1/"))
    }

    @Test
    fun secTunnelAnswersDropPrivateAndLoopback() {
        val mixed = listOf(
            java.net.InetAddress.getByName("8.8.4.4"),
            java.net.InetAddress.getByName("127.0.0.1"),
            java.net.InetAddress.getByName("192.168.1.1"),
            java.net.InetAddress.getByName("10.0.0.5"),
            java.net.InetAddress.getByName("172.16.0.9"),
            java.net.InetAddress.getByName("100.64.0.1"),
            java.net.InetAddress.getByName("169.254.1.1"),
            java.net.InetAddress.getByName("0.0.0.0"),
        )
        val filtered = DohDns.filterForHost("api2.sec-tunnel.com", mixed)
        assertEquals(listOf("8.8.4.4"), filtered.map { it.hostAddress })
        assertEquals(
            listOf("8.8.4.4"),
            DohDns.filterForHost("eu0.sec-tunnel.com", mixed).map { it.hostAddress },
        )
        // Other hosts are untouched: private answers can be legitimate.
        assertEquals(mixed.size, DohDns.filterForHost("router.local", mixed).size)
        assertEquals(mixed.size, DohDns.filterForHost("notsec-tunnel.com", mixed).size)
    }

    @Test
    fun publicAddressClassification() {
        assertTrue(DohDns.isPublicAddress(java.net.InetAddress.getByName("1.2.3.4")))
        assertFalse(DohDns.isPublicAddress(java.net.InetAddress.getByName("::1")))
        assertFalse(DohDns.isPublicAddress(java.net.InetAddress.getByName("fd00::1")))
        assertFalse(DohDns.isPublicAddress(java.net.InetAddress.getByName("fe80::1")))
        assertFalse(DohDns.isPublicAddress(java.net.InetAddress.getByName("224.0.0.1")))
    }

}
