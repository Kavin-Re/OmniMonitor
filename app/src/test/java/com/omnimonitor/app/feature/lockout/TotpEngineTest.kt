package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpEngineTest {
    // RFC 6238 ASCII seed "12345678901234567890"
    private val rfcSeed = "12345678901234567890".toByteArray(Charsets.US_ASCII)

    @Test
    fun rfc6238_exactSha1TestVectors_6And8Digits() {
        // 59s -> 94287082 (6-digit: 287082)
        assertEquals("94287082", TotpEngine.generateCodeAtTime(rfcSeed, 59L, 30, 8, TotpAlgorithm.SHA1))
        assertEquals("287082", TotpEngine.generateCodeAtTime(rfcSeed, 59L, 30, 6, TotpAlgorithm.SHA1))

        // 1111111109s -> 07081804 (6-digit: 081804)
        assertEquals("07081804", TotpEngine.generateCodeAtTime(rfcSeed, 1111111109L, 30, 8, TotpAlgorithm.SHA1))
        assertEquals("081804", TotpEngine.generateCodeAtTime(rfcSeed, 1111111109L, 30, 6, TotpAlgorithm.SHA1))

        // 1234567890s -> 89005924 (6-digit: 005924)
        assertEquals("89005924", TotpEngine.generateCodeAtTime(rfcSeed, 1234567890L, 30, 8, TotpAlgorithm.SHA1))
        assertEquals("005924", TotpEngine.generateCodeAtTime(rfcSeed, 1234567890L, 30, 6, TotpAlgorithm.SHA1))
    }

    @Test
    fun replayAndBruteForceGuardsWork_andClockSkewHintDetectsPlusMinus1Step() {
        val nowMs = 1_234_567_890L * 1000L
        val step = Math.floorDiv(1_234_567_890L, 30L)
        val validCode = TotpEngine.generateCodeForStep(rfcSeed, step)

        val accepted = TotpEngine.verifyWithGuards(rfcSeed, validCode, nowMs, lastAcceptedStep = step - 1, failedAttempts = 0, lockoutUntilUtc = 0L)
        assertTrue(accepted is TotpVerifyResult.Accepted)

        val replay = TotpEngine.verifyWithGuards(rfcSeed, validCode, nowMs, lastAcceptedStep = step, failedAttempts = 0, lockoutUntilUtc = 0L)
        assertTrue(replay is TotpVerifyResult.ReplayRejected)

        val prevCode = TotpEngine.generateCodeForStep(rfcSeed, step - 1)
        val skew = TotpEngine.verifyWithGuards(rfcSeed, prevCode, nowMs, lastAcceptedStep = -1L, failedAttempts = 0, lockoutUntilUtc = 0L)
        assertTrue(skew is TotpVerifyResult.ClockSkewHint)
        assertEquals(-1, (skew as TotpVerifyResult.ClockSkewHint).deltaSteps)

        val thirdFail = TotpEngine.verifyWithGuards(rfcSeed, "999999", nowMs, lastAcceptedStep = -1L, failedAttempts = 2, lockoutUntilUtc = 0L)
        assertTrue(thirdFail is TotpVerifyResult.Invalid)
        assertTrue((thirdFail as TotpVerifyResult.Invalid).lockoutUntilUtc > nowMs)

        val locked = TotpEngine.verifyWithGuards(rfcSeed, validCode, nowMs + 5_000L, lastAcceptedStep = -1L, failedAttempts = 3, lockoutUntilUtc = nowMs + 30_000L)
        assertTrue(locked is TotpVerifyResult.BruteForceLocked)
    }

    @Test
    fun recoveryCodes_areSingleUseAndSaltedHashed() {
        val (plain, entities) = TotpEngine.generateRecoveryCodes(count = 4, nowUtcMs = 1000L)
        assertEquals(4, plain.size)
        assertTrue(TotpEngine.matchesRecoveryCode(plain[0], entities[0]))
        assertFalse(TotpEngine.matchesRecoveryCode(plain[0], entities[0].copy(used = true)))
        assertFalse(TotpEngine.matchesRecoveryCode("WRONG-CODE", entities[0]))
    }

    @Test
    fun partnerDigestCsv_neutralizesFormulaInjection() {
        val csv = PartnerDigestExporter.exportPrivacyMinimalCsv(
            rules = listOf(
                LockRuleEntity("r1", "=cmd|' /C calc'!A0", true, 3_600_000L, 0L, 0, 0L, "UTC", 4, false, true, false, 1000L)
            ),
            usages = listOf(LockPoolUsageEntity("r1", "2026-12-24_H4_UTC", "*", -1, 1_800_000L, false, 1000L)),
            events = emptyList<LockEventEntity>()
        )
        assertTrue(csv.contains("\"'=cmd|' /C calc'!A0\""))
    }
}
