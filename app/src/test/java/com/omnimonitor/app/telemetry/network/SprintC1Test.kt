package com.omnimonitor.app.telemetry.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SprintC1Test {
    @Test
    fun wifiChannelAndQrPayload_workCorrectly() {
        assertEquals(6, NetworkDeepToolsC1.frequencyToWifiChannel(2437))
        assertEquals(36, NetworkDeepToolsC1.frequencyToWifiChannel(5180))
        val qr = NetworkDeepToolsC1.buildWifiQrPayload("Home;Net", "pass:123")
        assertEquals("WIFI:T:WPA;S:Home\\;Net;P:pass\\:123;H:false;;", qr)
    }

    @Test
    fun lanEnumerationAndSsrfGuard_workCorrectly() {
        val hosts = NetworkDeepToolsC1.enumerateSubnetHostsIpOnly("192.168.1.0/24", maxHosts = 10)
        assertEquals(10, hosts.size)
        assertEquals("192.168.1.1", hosts.first())

        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("169.254.169.254")))
        assertTrue(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("10.0.0.1")))
        assertFalse(NetworkDeepToolsC1.isSsrfBlockedAddress(InetAddress.getByName("1.1.1.1")))
    }
}
