package com.omnimonitor.app.core.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCompanionServerTest {

    @Test
    fun `isAuthorized uses constant-time bearer matching and rejects invalid headers`() {
        val token = WebCompanionServer.generate256BitToken()
        assertTrue(WebCompanionServer.isAuthorized("Bearer $token", token))
        assertTrue(WebCompanionServer.isAuthorized("bearer $token", token))
        val flippedLast = if (token.last() == '0') '1' else '0'
        assertFalse(WebCompanionServer.isAuthorized("Bearer ${token.dropLast(1)}$flippedLast", token))
        assertFalse(WebCompanionServer.isAuthorized("Basic $token", token))
        assertFalse(WebCompanionServer.isAuthorized(null, token))
    }

    @Test
    fun `isAllowedHostAndOrigin blocks DNS rebinding and non-loopback origins`() {
        assertTrue(WebCompanionServer.isAllowedHostAndOrigin("127.0.0.1:8765", null, 8765))
        assertTrue(WebCompanionServer.isAllowedHostAndOrigin("localhost:8765", "http://localhost:8765", 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin("evil.com:8765", null, 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin("127.0.0.1:8765", "https://evil.com", 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin(null, null, 8765))
    }
}
