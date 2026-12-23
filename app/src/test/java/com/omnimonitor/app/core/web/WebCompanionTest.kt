package com.omnimonitor.app.core.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCompanionTest {
    @Test
    fun generate256BitToken_produces64HexChars() {
        val token = WebCompanionServer.generate256BitToken()
        assertEquals(64, token.length)
        assertTrue(token.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun isAuthorized_validatesBearerTokenStrictly() {
        val token = "abcd1234"
        assertTrue(WebCompanionServer.isAuthorized("Bearer abcd1234", token))
        assertFalse(WebCompanionServer.isAuthorized("Bearer wrong", token))
        assertFalse(WebCompanionServer.isAuthorized(null, token))
    }
}
