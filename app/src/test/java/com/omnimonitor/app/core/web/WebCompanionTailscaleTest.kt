package com.omnimonitor.app.core.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCompanionTailscaleTest {
    @Test
    fun webCompanion_tailscaleCgnatValidation() {
        assertTrue(WebCompanionServer.isTailscaleCgnatIp("100.64.0.1"))
        assertTrue(WebCompanionServer.isTailscaleCgnatIp("100.127.255.254"))
        assertFalse(WebCompanionServer.isTailscaleCgnatIp("100.63.0.1"))
        assertFalse(WebCompanionServer.isTailscaleCgnatIp("192.168.1.50"))
        assertTrue(
            WebCompanionServer.isAllowedHostAndOrigin(
                "100.100.10.2:8765",
                "http://100.100.10.2:8765",
                8765,
                "100.100.10.2"
            )
        )
    }
}
