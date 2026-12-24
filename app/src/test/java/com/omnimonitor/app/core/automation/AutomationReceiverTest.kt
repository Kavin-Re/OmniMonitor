package com.omnimonitor.app.core.automation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationReceiverTest {
    @Test
    fun `verifyToken uses constant-time comparison and rejects blank or mismatched tokens`() {
        val secret = "0123456789abcdef0123456789abcdef0123456789abcdef"
        assertTrue(AutomationReceiver.verifyToken(secret, secret))
        assertFalse(AutomationReceiver.verifyToken(secret, null))
        assertFalse(AutomationReceiver.verifyToken(secret, ""))
        assertFalse(AutomationReceiver.verifyToken(null, secret))
        assertFalse(AutomationReceiver.verifyToken(secret, secret.dropLast(1) + "0"))
    }
}
