package com.omnimonitor.app.telemetry.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetworkDeepToolsC1Test {
    @Test
    fun isSsrfBlockedAddress_blocksPrivateCgnatMetadataAndIpv6Ula() {
        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("100.64.1.1")))
        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("169.254.169.254")))
        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("fd00::1")))
        assertFalse(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test
    fun enumerateSubnetHostsIpOnly_rejectsInvalidOctets() {
        assertTrue(NetworkDeepToolsC1.enumerateSubnetHostsIpOnly("999.1.1").isEmpty())
        assertTrue(NetworkDeepToolsC1.enumerateSubnetHostsIpOnly("abc.1.1").isEmpty())
        assertEquals(3, NetworkDeepToolsC1.enumerateSubnetHostsIpOnly("192.168.1.0/24", maxHosts = 3).size)
    }

    @Test
    fun queryRdap_rejectsPathTraversal() = runBlocking {
        val res = NetworkDeepToolsC1.queryRdap("example.com/../../admin")
        assertTrue(res.contains("rejected", ignoreCase = true))
    }
}
