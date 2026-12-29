package com.v2ray.ang.core

import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.omni.engines.EngineNet
import com.v2ray.ang.omni.engines.EngineProof
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.ServerSocket

/**
 * The shared lifecycle failures behind the 1.0.6 free-engine reports:
 * a fixed sidecar port held by the previous session, auxiliary ports
 * nobody checked, a proof that judged the old tunnel, and a dead local
 * proxy masking the real discovery error.
 */
class QuicLifecycleTest {

    private fun profile(type: EConfigType) = ProfileItem.create(type).apply {
        remarks = "test"
        server = "example.com"
        serverPort = "443"
        username = "user"
        password = "secret-pass"
    }

    @Test
    fun sessionPortsCoverAuxiliaryListeners() {
        assertEquals(listOf(18003), QuicCore.of(profile(EConfigType.BYEDPI)).sessionPorts)
        // Geph's control listener is null; only its HTTP proxy on port+2
        // sits beside the SOCKS listener.
        assertEquals(
            listOf(18003, 18005),
            QuicCore.of(profile(EConfigType.GEPH)).sessionPorts,
        )
    }

    @Test
    fun withQuicPortRewritesExactlyTheLoopbackSocksOutbound() {
        val content = """
            {"outbounds":[
              {"protocol":"socks","tag":"proxy","settings":{"address":"127.0.0.1","port":18003}},
              {"protocol":"freedom","tag":"direct","settings":{}}
            ]}
        """.trimIndent()
        val rewritten = QuicCoreManager.withQuicPort(content, 18003, 18107)
        val outbounds = JsonParser.parseString(rewritten!!).asJsonObject
            .getAsJsonArray("outbounds")
        assertEquals(
            18107,
            outbounds[0].asJsonObject.getAsJsonObject("settings").get("port").asInt,
        )
        // Ambiguous or absent matches rewrite nothing: traffic must never
        // be sent to a listener whose ownership is unknown.
        assertNull(QuicCoreManager.withQuicPort(content, 9999, 18107))
        val two = """
            {"outbounds":[
              {"protocol":"socks","settings":{"address":"127.0.0.1","port":18003}},
              {"protocol":"socks","settings":{"address":"127.0.0.1","port":18003}}
            ]}
        """.trimIndent()
        assertNull(QuicCoreManager.withQuicPort(two, 18003, 18107))
        assertNull(QuicCoreManager.withQuicPort("not json", 18003, 18107))
    }

    @Test
    fun awaitPortsFreeWaitsForThePreviousListenerToClose() {
        val held = ServerSocket(0)
        val port = held.localPort
        assertFalse(QuicCoreManager.portFree(port))
        val closer = Thread {
            Thread.sleep(300L)
            held.close()
        }
        closer.start()
        assertTrue(QuicCoreManager.awaitPortsFree(listOf(port), 3_000L))
        closer.join()
        // A port that never frees is reported, not waited on forever.
        val stuck = ServerSocket(0)
        try {
            assertFalse(QuicCoreManager.awaitPortsFree(listOf(stuck.localPort), 300L))
        } finally {
            stuck.close()
        }
    }

    @Test
    fun proofGateNeverAcceptsTheOldTunnelDuringASwitch() {
        // Running at entry, no transition yet: the old session's traffic.
        assertFalse(EngineProof.gateOpen(sawTransition = false, runningAtEntry = true, elapsedMs = 500L))
        // Stop/start of the new session seen: its traffic may prove it.
        assertTrue(EngineProof.gateOpen(sawTransition = true, runningAtEntry = true, elapsedMs = 500L))
        // Cold start: nothing was running, so nothing old can be proven.
        assertTrue(EngineProof.gateOpen(sawTransition = false, runningAtEntry = false, elapsedMs = 0L))
        // Re-proving a live session that never transitioned: grace opens it.
        assertTrue(EngineProof.gateOpen(sawTransition = false, runningAtEntry = true, elapsedMs = 5_000L))
    }

    @Test
    fun deadLocalProxyIsItsOwnPersianStage() {
        val described = EngineNet.describe(
            ConnectException("Failed to connect to 127.0.0.1:10808"),
        )
        assertTrue(described.contains("پروکسی محلی"), described)
        assertTrue(described.contains("10808"), described)
    }
}
