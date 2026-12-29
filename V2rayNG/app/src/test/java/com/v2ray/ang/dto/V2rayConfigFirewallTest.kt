package com.v2ray.ang.dto

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** PattNG P86/P87: the block outbound is freedom with a blocking firewall rule, not blackhole. */
class V2rayConfigFirewallTest {

    @Test
    fun freedomFirewallSurvivesConfigRoundTrip() {
        val json = """
            {
              "outbounds": [
                {
                  "protocol": "freedom",
                  "settings": { "firewall": [ { "action": "block", "delay": 0 } ] },
                  "tag": "block"
                }
              ]
            }
        """.trimIndent()

        val config = Gson().fromJson(json, V2rayConfig::class.java)
        val block = config.outbounds.single()
        assertEquals("freedom", block.protocol)
        assertEquals("block", block.tag)
        assertEquals("block", block.settings?.firewall?.single()?.action)

        val written = JsonParser.parseString(Gson().toJson(config)).asJsonObject
        val rule = written.getAsJsonArray("outbounds")[0].asJsonObject
            .getAsJsonObject("settings").getAsJsonArray("firewall")[0].asJsonObject
        assertEquals("block", rule.get("action").asString)
        assertEquals(0, rule.get("delay").asInt)
    }
}
