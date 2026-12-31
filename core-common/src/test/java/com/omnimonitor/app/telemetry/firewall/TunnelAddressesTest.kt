package com.omnimonitor.app.telemetry.firewall

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelAddressesTest {
    @Test
    fun tunnelLeavesTheRangesOfHomeRoutersFree() {
        for (text in listOf(TunnelAddresses.PHONE_V4, TunnelAddresses.DNS_V4)) {
            val address = InetAddress.getByName(text)
            assertFalse("$text is private", address.isSiteLocalAddress)
            val bytes = address.address.map { it.toInt() and 0xFF }
            assertTrue("$text is outside 100.64.0.0/10", bytes[0] == 100 && bytes[1] in 64..127)
        }
    }

    @Test
    fun onlyTheTunnelsOwnServerIsSkippedAsUpstream() {
        assertTrue(TunnelAddresses.isOwn(InetAddress.getByName("100.127.0.1")))
        assertTrue(TunnelAddresses.isOwn(InetAddress.getByName("fd00:127:0:0:0:0:0:1")))
        assertFalse(TunnelAddresses.isOwn(InetAddress.getByName("10.0.0.1")))
    }
}
