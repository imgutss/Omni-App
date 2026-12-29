package com.v2ray.ang.omni.engines

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EngineDiscoveryTest {

    @Test
    fun dohTxtRecordsAreParsed() {
        val parsed = DohDns.parseDohTxt(
            """
            {"Status":0,"Answer":[
              {"name":"x.","type":16,"TTL":60,"data":"\"proxy1.example.net\""},
              {"name":"x.","type":1,"TTL":60,"data":"192.0.2.1"},
              {"name":"x.","type":16,"TTL":60,"data":"\"proxy2.example.net\""}
            ]}
            """.trimIndent(),
        )
        assertEquals(2, parsed.size)
        assertTrue(DohDns.parseDohTxt("""{"Status":3}""").isEmpty())
    }

}
