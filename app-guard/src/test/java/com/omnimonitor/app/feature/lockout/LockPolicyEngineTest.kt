package com.omnimonitor.app.feature.lockout

import android.content.pm.ApplicationInfo
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class LockPolicyEngineTest {
    private fun baseRule() = LockRuleEntity(
        ruleId = "games_pool",
        name = "Games Pool",
        isPoolRule = true,
        dailyBudgetMs = 3_600_000L,
        maxSessionMs = 1_800_000L,
        cooldownMinutes = 15,
        gapForgivenessMs = 240_000L,
        zoneId = "America/New_York",
        resetHour = 4,
        rolloverEnabled = false,
        enabled = true,
        strictMode = false,
        updatedAtUtc = 1000L
    )

    @Test
    fun tighteningIsInstant_looseningRequiresAuth() {
        val base = baseRule()
        val tighter = base.copy(dailyBudgetMs = 1_800_000L, cooldownMinutes = 30)
        val tightRes = LockPolicyEngine.authorizeLoosening(base, tighter, authGranted = false)
        assertTrue(tightRes is PolicyMutationResult.Allowed)

        val looserBudget = base.copy(dailyBudgetMs = 7_200_000L)
        val deniedBudget = LockPolicyEngine.authorizeLoosening(base, looserBudget, authGranted = false)
        assertTrue(deniedBudget is PolicyMutationResult.Denied)
        assertTrue((deniedBudget as PolicyMutationResult.Denied).reasons.contains("INCREASE_DAILY_BUDGET"))

        val earlierReset = base.copy(resetHour = 2)
        val deniedReset = LockPolicyEngine.authorizeLoosening(base, earlierReset, authGranted = false)
        assertTrue(deniedReset is PolicyMutationResult.Denied)
        assertTrue((deniedReset as PolicyMutationResult.Denied).reasons.contains("EARLIER_RESET_HOUR"))

        val allowedWithAuth = LockPolicyEngine.authorizeLoosening(base, looserBudget, authGranted = true)
        assertTrue(allowedWithAuth is PolicyMutationResult.Allowed)
    }

    @Test
    fun cycleKey_handlesDstSpringForwardAndFallBackSafely() {
        // 2025-03-09 in America/New_York is spring-forward (23h day; 02:00 jumps to 03:00 EDT)
        val beforeReset = ZonedDateTime.parse("2025-03-09T01:30:00-05:00[America/New_York]").toInstant().toEpochMilli()
        val afterReset = ZonedDateTime.parse("2025-03-09T04:30:00-04:00[America/New_York]").toInstant().toEpochMilli()
        assertEquals("2025-03-08_H4_America/New_York", LockPolicyEngine.computeCycleKey(beforeReset, "America/New_York", 4))
        assertEquals("2025-03-09_H4_America/New_York", LockPolicyEngine.computeCycleKey(afterReset, "America/New_York", 4))

        // 2025-11-02 in America/New_York is fall-back (25h day)
        val fallBefore = ZonedDateTime.parse("2025-11-02T01:30:00-05:00[America/New_York]").toInstant().toEpochMilli()
        val fallAfter = ZonedDateTime.parse("2025-11-02T04:30:00-05:00[America/New_York]").toInstant().toEpochMilli()
        assertEquals("2025-11-01_H4_America/New_York", LockPolicyEngine.computeCycleKey(fallBefore, "America/New_York", 4))
        assertEquals("2025-11-02_H4_America/New_York", LockPolicyEngine.computeCycleKey(fallAfter, "America/New_York", 4))
    }

    @Test
    fun gameClassifier_neverAutoLocksChromeOrGms_andAddsWebAppsUnlessExcluded() {
        assertFalse(GameClassifier.isIncludedInPool(GameCandidateInfo("com.android.chrome", ApplicationInfo.CATEGORY_GAME, manualOverride = "INCLUDE")))
        assertFalse(GameClassifier.isIncludedInPool(GameCandidateInfo("com.google.android.gms", ApplicationInfo.CATEGORY_GAME)))
        assertTrue(GameClassifier.isIncludedInPool(GameCandidateInfo("com.supercell.clashroyale", ApplicationInfo.CATEGORY_GAME)))

        val webApp = GameCandidateInfo("org.chromium.webapk.a1234", ApplicationInfo.CATEGORY_UNDEFINED)
        assertTrue(GameClassifier.isIncludedInPool(webApp))
        assertFalse(GameClassifier.isIncludedInPool(webApp.copy(manualOverride = "EXCLUDE")))

        // Part of Android itself, so the owner decides.
        val instantApps = GameCandidateInfo("com.google.android.instantapps.supervisor", ApplicationInfo.CATEGORY_UNDEFINED)
        assertEquals(GameClassification.PWA_HEURISTIC_CANDIDATE, GameClassifier.classify(instantApps))
        assertFalse(GameClassifier.isIncludedInPool(instantApps))
    }

    @Test
    fun trustedTimeClock_detectsBackwardWallClockTamper() {
        val anchor = MonotonicTimeAnchor(anchorUtcMs = 1_700_000_000_000L, anchorElapsedMs = 10_000L, anchorBootId = "boot-1")
        val reading = TrustedTimeClock.fromAnchor(
            anchor = anchor,
            currentBootId = "boot-1",
            elapsedRealtimeMs = 70_000L,
            wallClockUtcMs = 1_699_000_000_000L
        )
        assertTrue(reading.clockTamperSuspected)
        assertEquals(1_700_000_060_000L, reading.trustedUtcMs)
    }

    @Test
    fun trustedTimeClock_detectsForwardWallClockTamper() {
        val anchor = MonotonicTimeAnchor(anchorUtcMs = 1_700_000_000_000L, anchorElapsedMs = 10_000L, anchorBootId = "boot-1")
        val reading = TrustedTimeClock.fromAnchor(
            anchor = anchor,
            currentBootId = "boot-1",
            elapsedRealtimeMs = 70_000L,
            wallClockUtcMs = 1_700_086_400_000L // +24h forward jump
        )
        assertTrue(reading.clockTamperSuspected)
        assertEquals(1_700_000_120_000L, reading.trustedUtcMs)
    }
}
