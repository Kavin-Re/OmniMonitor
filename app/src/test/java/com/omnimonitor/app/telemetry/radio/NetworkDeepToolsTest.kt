package com.omnimonitor.app.telemetry.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkDeepToolsTest {
    @Test
    fun buildDnsAQuery_constructsValidHeaderAndQuestion() {
        val pkt = NetworkDeepTools.buildDnsAQuery("example.com")
        // Header (12) + 7 ('example') + 1 + 3 ('com') + 1 + 1 (root) + 4 (QTYPE+QCLASS) = 29
        assertEquals(29, pkt.size)
        assertEquals(0x12.toByte(), pkt[0])
        assertEquals(0x34.toByte(), pkt[1])
        assertTrue(String(pkt, Charsets.US_ASCII).contains("example"))
    }
}
