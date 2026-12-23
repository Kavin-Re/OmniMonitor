package com.omnimonitor.app.telemetry.firewall

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsBlocklistTest {
    @Test
    fun isTrackerDomain_matchesExactAndSubdomainsOnly() {
        assertTrue(DnsBlocklist.isTrackerDomain("doubleclick.net"))
        assertTrue(DnsBlocklist.isTrackerDomain("ad.doubleclick.net"))
        assertTrue(DnsBlocklist.isTrackerDomain("app-measurement.com"))
        assertFalse(DnsBlocklist.isTrackerDomain("example.com"))
        assertFalse(DnsBlocklist.isTrackerDomain("notdoubleclick.net"))
        assertFalse(DnsBlocklist.isTrackerDomain(null))
    }
}
