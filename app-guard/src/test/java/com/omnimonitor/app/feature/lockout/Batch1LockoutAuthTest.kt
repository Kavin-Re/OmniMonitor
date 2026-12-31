package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch1LockoutAuthTest {
    private fun baseRule(budgetMs: Long = 600_000L, maxSessionMs: Long = 1_800_000L) = LockRuleEntity(
        ruleId = "games",
        name = "Games",
        isPoolRule = true,
        dailyBudgetMs = budgetMs,
        maxSessionMs = maxSessionMs,
        cooldownMinutes = 10,
        gapForgivenessMs = 180_000L,
        rolloverEnabled = false,
        strictMode = false,
        resetHour = 4,
        zoneId = "UTC",
        enabled = true,
        updatedAtUtc = 1L
    )

    @Test
    fun saveGrace_lastsFullTwoMinutesAndSkipsZeroBudget() {
        val rule = baseRule(budgetMs = 600_000L)
        val tick1 = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = LockPoolUsageEntity("games", "c1", "*", -1, usedMs = 599_000L, saveGraceUsed = false, lastUpdatedUtc = 1L),
                visiblePackages = setOf("com.game"),
                lockedMembers = setOf("com.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 0L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 2_000L
            )
        )
        assertEquals(EnforcementAction.SAVE_GRACE_ACTIVE, tick1.action)

        val tick2 = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = LockPoolUsageEntity("games", "c1", "*", -1, usedMs = 601_000L, saveGraceUsed = false, lastUpdatedUtc = 2L),
                visiblePackages = setOf("com.game"),
                lockedMembers = setOf("com.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 0L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertEquals(EnforcementAction.SAVE_GRACE_ACTIVE, tick2.action)

        val tick3 = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = LockPoolUsageEntity("games", "c1", "*", -1, usedMs = 720_000L, saveGraceUsed = true, lastUpdatedUtc = 3L),
                visiblePackages = setOf("com.game"),
                lockedMembers = setOf("com.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 0L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertEquals(EnforcementAction.LOCKED_BUDGET_EXHAUSTED, tick3.action)

        val zeroTick = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = baseRule(budgetMs = 0L),
                poolUsage = null,
                visiblePackages = setOf("com.game"),
                lockedMembers = setOf("com.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 0L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertEquals(EnforcementAction.LOCKED_BUDGET_EXHAUSTED, zeroTick.action)
    }

    @Test
    fun continuousSession_resetsAfterGapExceedsForgiveness() {
        val rule = baseRule(budgetMs = 3_600_000L)
        val res = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = null,
                visiblePackages = setOf("com.game"),
                lockedMembers = setOf("com.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 1_500_000L,
                gapSinceLastActiveMs = 200_000L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertTrue(res.resetContinuousSession)
    }

    @Test
    fun lockPolicyEngine_rejectsAnyResetHourChangeWithoutAuth() {
        val existing = baseRule().copy(resetHour = 4)
        val later = existing.copy(resetHour = 8)
        val res = LockPolicyEngine.authorizeLoosening(existing, later, authGranted = false)
        assertTrue(res is PolicyMutationResult.Denied)
    }

    @Test
    fun totpVerificationService_rejectsNullOrDisabledConfig() = runBlocking {
        val outcome = TotpVerificationService.verifyAndPersist(FakeLockDao(), "123456", 1000L, 1000L)
        assertFalse(outcome.authorized)
        assertEquals("No PIN or authenticator is set up yet.", outcome.message)

        // Even the right code does not count while the authenticator is turned off.
        val secret = ByteArray(20) { it.toByte() }
        val off = TotpConfigEntity(1, false, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L)
        val code = TotpEngine.generateCodeAtTime(secret, 1L)
        assertFalse(TotpVerificationService.verifyAndPersist(FakeLockDao(off), code, 1000L, 1000L) { secret }.authorized)
    }
}
