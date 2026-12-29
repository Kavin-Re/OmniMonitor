package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchCGuestAndBiometricTest {

    @Test
    fun startGuestVisit_allowsUpTo30DaysAnd1HourTtl() {
        val secret = ByteArray(20) { (it + 7).toByte() }
        val nowUtc = 1_700_000_000_000L
        val thirtyDaysMin = 43_200
        val cmd = ParentCommandEngine.signCommand(
            secretBytes = secret,
            type = ParentCommandType.START_GUEST_VISIT,
            ruleId = "games_pool",
            valueMinutes = thirtyDaysMin,
            sequence = 1L,
            issuedAtUtc = nowUtc,
            ttlMs = 60 * 60_000L
        )
        assertEquals(thirtyDaysMin, cmd.valueMinutes)
        val verified = ParentCommandEngine.verifyToken(
            secretBytes = secret,
            token = cmd.toTokenString(),
            nowUtcMs = nowUtc + 45 * 60_000L,
            lastAcceptedSequence = 0L
        )
        assertTrue(verified is CommandVerifyResult.Valid)
    }
}
