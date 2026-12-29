package com.v2ray.ang.omni.dnstunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DnsTunnelTest {

    private val noiseKey = "a".repeat(64)

    @Test
    fun `simple form builds every engine that takes domain and key`() {
        val master = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.MASTERDNS, "t.example.com", "secret-key"),
        )
        assertNotNull(master)
        assertEquals(DnsTunnelEngine.MASTERDNS, DnsTunnelEngine.ofProfile(master!!))
        assertEquals("t.example.com", DnsTunnelProfiles.domainOf(master))
        assertTrue(DnsTunnelProfiles.resolversOf(master).size >= 3)

        val cotten = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.COTTENDNS, "t.example.com", "secret-key"),
        )
        assertNotNull(cotten)
        assertEquals(DnsTunnelEngine.COTTENDNS, DnsTunnelEngine.ofProfile(cotten!!))

        for (engine in listOf(
            DnsTunnelEngine.DNSTT_OFFICIAL, DnsTunnelEngine.DNSTT_COMPAT,
            DnsTunnelEngine.NOIZDNS, DnsTunnelEngine.VAYDNS, DnsTunnelEngine.SOAR,
        )) {
            val profile = DnsTunnelProfiles.build(
                DnsTunnelSimpleInput(engine, "t.example.com", noiseKey),
            )
            assertNotNull(profile, engine.displayName)
            assertEquals(engine, DnsTunnelEngine.ofProfile(profile!!))
        }

        val slipstream = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.SLIPSTREAM, "t.example.com"),
        )
        assertNotNull(slipstream)
    }

    @Test
    fun `invalid key is rejected instead of saved`() {
        assertNull(
            DnsTunnelProfiles.build(
                DnsTunnelSimpleInput(DnsTunnelEngine.DNSTT_OFFICIAL, "t.example.com", "not-hex"),
            ),
        )
        assertNull(
            DnsTunnelProfiles.build(
                DnsTunnelSimpleInput(DnsTunnelEngine.MASTERDNS, "t.example.com", ""),
            ),
        )
    }

    @Test
    fun `stealth mode uses real engine knobs`() {
        val noiz = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(
                DnsTunnelEngine.NOIZDNS, "t.example.com", noiseKey,
                mode = DnsTunnelMode.STEALTH,
            ),
        )!!
        assertTrue(noiz.dnsttStealth == true)
        assertEquals(90, noiz.dnsttMaxPayload)
        assertEquals("doh", noiz.dnsttTransport)

        val master = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(
                DnsTunnelEngine.MASTERDNS, "t.example.com", "secret",
                mode = DnsTunnelMode.STEALTH,
            ),
        )!!
        assertEquals(
            "1",
            DnsTunnelProfiles.masterDocumentField(master.masterDnsConfig.orEmpty(), "PACKET_DUPLICATION_COUNT"),
        )
        assertEquals(
            "80",
            DnsTunnelProfiles.masterDocumentField(master.masterDnsConfig.orEmpty(), "MAX_UPLOAD_MTU"),
        )

        val cotten = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(
                DnsTunnelEngine.COTTENDNS, "t.example.com", "secret",
                mode = DnsTunnelMode.STEALTH,
            ),
        )!!
        assertTrue(cotten.masterDnsConfig.orEmpty().contains("RESOLVER_TRANSPORT = \"dot\""))
        assertTrue(cotten.masterDnsConfig.orEmpty().contains("DNS_PADDING_BLOCK_SIZE = 128"))
    }

    @Test
    fun `ssh chain only where the engine supports it`() {
        val withSsh = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(
                DnsTunnelEngine.NOIZDNS, "t.example.com", noiseKey,
                sshUsername = "user", sshPassword = "pass",
            ),
        )
        assertNotNull(withSsh)
        assertTrue(withSsh!!.dnsttSshEnabled == true)

        assertNull(
            DnsTunnelProfiles.build(
                DnsTunnelSimpleInput(
                    DnsTunnelEngine.DNSTT_OFFICIAL, "t.example.com", noiseKey,
                    sshUsername = "user", sshPassword = "pass",
                ),
            ),
        )
    }

    @Test
    fun `withResolvers keeps multi resolver pool and caps single resolver engines`() {
        val master = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.MASTERDNS, "t.example.com", "secret"),
        )!!
        val pooled = DnsTunnelProfiles.withResolvers(master, listOf("9.9.9.9", "8.8.8.8"))!!
        assertEquals(listOf("9.9.9.9", "8.8.8.8"), DnsTunnelProfiles.resolversOf(pooled))

        val official = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.DNSTT_OFFICIAL, "t.example.com", noiseKey),
        )!!
        val single = DnsTunnelProfiles.withResolvers(official, listOf("9.9.9.9", "8.8.8.8"))!!
        assertEquals(listOf("9.9.9.9"), DnsTunnelProfiles.resolversOf(single))
    }

    @Test
    fun `share link round trips through the importer`() {
        for (input in listOf(
            DnsTunnelSimpleInput(DnsTunnelEngine.MASTERDNS, "t.example.com", "secret"),
            DnsTunnelSimpleInput(DnsTunnelEngine.COTTENDNS, "t.example.com", "secret"),
            DnsTunnelSimpleInput(DnsTunnelEngine.NOIZDNS, "t.example.com", noiseKey),
            DnsTunnelSimpleInput(DnsTunnelEngine.SLIPSTREAM, "t.example.com"),
        )) {
            val profile = DnsTunnelProfiles.build(input)!!
            val link = DnsTunnelProfiles.shareLink(profile)
            assertTrue(link.isNotEmpty(), input.engine.displayName)
            val parsed = DnsTunnelProfiles.parseLink(link)
            assertNotNull(parsed, link)
            assertEquals(input.engine, DnsTunnelEngine.ofProfile(parsed!!))
            assertEquals("t.example.com", DnsTunnelProfiles.domainOf(parsed))
        }
        assertNull(DnsTunnelProfiles.parseLink("https://example.com/not-a-tunnel"))
    }

    @Test
    fun `dns wire query carries EDNS and reply parsing finds OPT and hijack shape`() {
        val query = DnsWire.buildQuery("example.com", 0x1234)
        assertEquals(1, query[11].toInt()) // one additional (OPT)
        // Minimal NOERROR reply: header + question echo + one A answer + OPT.
        val reply = buildReply(id = 0x1234, rcode = 0, answers = 1, withOpt = true)
        val parsed = DnsWire.parseReply(0x1234, reply)
        assertNotNull(parsed)
        assertEquals(0, parsed!!.rcode)
        assertEquals(1, parsed.answerCount)
        assertTrue(parsed.hasOpt)
        assertNull(DnsWire.parseReply(0x9999, reply))

        val nxdomain = DnsWire.parseReply(0x1234, buildReply(0x1234, rcode = 3, answers = 0, withOpt = false))
        assertEquals(3, nxdomain!!.rcode)
        assertEquals(0, nxdomain.answerCount)
    }

    private fun buildReply(id: Int, rcode: Int, answers: Int, withOpt: Boolean): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write((id ushr 8) and 255); out.write(id and 255)
        out.write(0x81); out.write(0x80 or rcode)
        out.write(byteArrayOf(0, 1, 0, answers.toByte(), 0, 0, 0, if (withOpt) 1 else 0))
        // question: example.com A IN
        out.write(7); out.write("example".toByteArray()); out.write(3); out.write("com".toByteArray())
        out.write(0); out.write(byteArrayOf(0, 1, 0, 1))
        repeat(answers) {
            out.write(byteArrayOf(0xc0.toByte(), 0x0c, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 93, 184.toByte(), 216.toByte(), 34))
        }
        if (withOpt) {
            out.write(0)
            out.write(byteArrayOf(0, 41, 0x04, 0xd0.toByte(), 0, 0, 0, 0, 0, 0))
        }
        return out.toByteArray()
    }

    @Test
    fun `ranking puts healthy non hijacking resolvers first`() {
        val hijacker = DiscoveredResolver(
            "1.2.3.4", ResolverTransport.UDP, answered = true, medianRttMs = 5,
            successRate = 1.0, edns = true, maxAnswerBytes = 512, nxdomainHijack = true,
        )
        val healthy = DiscoveredResolver(
            "8.8.8.8", ResolverTransport.UDP, answered = true, medianRttMs = 40,
            successRate = 1.0, edns = true, maxAnswerBytes = 512,
        )
        val dead = DiscoveredResolver("9.9.9.9", ResolverTransport.UDP, answered = false)
        val ranked = DnsResolverDiscovery.rank(listOf(dead, hijacker, healthy))
        assertEquals("8.8.8.8", ranked.first().endpoint)
        assertFalse(ranked.first().nxdomainHijack)
        assertEquals("9.9.9.9", ranked.last().endpoint)
    }

    @Test
    fun `race candidates pool multi resolver engines and fan out single ones`() {
        val master = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.MASTERDNS, "t.example.com", "secret"),
        )!!
        val official = DnsTunnelProfiles.build(
            DnsTunnelSimpleInput(DnsTunnelEngine.DNSTT_OFFICIAL, "t.example.com", noiseKey),
        )!!
        val candidates = DnsTunnelRace.candidates(
            listOf(master, official),
            listOf("9.9.9.9", "8.8.8.8", "1.1.1.1"),
        )
        assertEquals(1 + 3, candidates.size)
        assertEquals(3, DnsTunnelProfiles.resolversOf(candidates.first()).size)
    }

    @Test
    fun `installer script is real and domain specific`() {
        val master = DnsTunnelServerInstaller.script(DnsTunnelEngine.MASTERDNS, "t.example.com")
        assertTrue(master.startsWith("#!/usr/bin/env bash"))
        assertTrue(master.contains("DOMAIN=\"t.example.com\""))
        assertTrue(master.contains("masterking32/MasterDnsVPN"))
        assertTrue(master.contains("systemctl enable --now omni-masterdns"))
        assertTrue(master.contains("encrypt_key.txt"))

        val dnstt = DnsTunnelServerInstaller.script(DnsTunnelEngine.NOIZDNS, "t.example.com")
        assertTrue(dnstt.contains("dnstt-server -gen-key"))
        assertTrue(dnstt.contains("-udp :53"))
        assertTrue(dnstt.contains("server.pub"))
    }
}
