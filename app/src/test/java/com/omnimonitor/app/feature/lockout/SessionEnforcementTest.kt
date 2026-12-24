package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEnforcementTest {
    private fun rule() = LockRuleEntity(
        ruleId = "games",
        name = "Games",
        isPoolRule = true,
        dailyBudgetMs = 3_600_000L, // 60m
        maxSessionMs = 1_800_000L, // 30m
        cooldownMinutes = 15,
        gapForgivenessMs = 240_000L, // 4m
        zoneId = "UTC",
        resetHour = 4,
        rolloverEnabled = false,
        enabled = true,
        strictMode = false,
        updatedAtUtc = 1000L
    )

    @Test
    fun screenOffOrKeyguard_pausesCounting() {
        val res = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule(),
                poolUsage = null,
                visiblePackages = setOf("com.game.one"),
                lockedMembers = setOf("com.game.one"),
                isInteractive = false,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 60_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 10_000L
            )
        )
        assertTrue(res.pauseCounting)
        assertEquals(EnforcementAction.NONE, res.action)
    }

    @Test
    fun dndActive_suppressesNoisyWarningToPillOnly() {
        val usage = LockPoolUsageEntity("games", "2026-12-24_H4_UTC", "*", -1, 3_300_000L, false, 1000L) // 5m left
        val res = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule(),
                poolUsage = usage,
                visiblePackages = setOf("com.game.one"),
                lockedMembers = setOf("com.game.one"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                continuousSessionMs = 60_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 10_000L
            )
        )
        assertEquals(EnforcementAction.WARNING_SUPPRESSED_PILL_ONLY, res.action)
        assertEquals(5, res.warningMinutesLeft)
    }

    @Test
    fun saveGraceIsOneTimeOnly_andSplitScreenVisibleWindowTriggersLock() {
        val exhaustedFirst = LockPoolUsageEntity("games", "2026-12-24_H4_UTC", "*", -1, 3_600_000L, saveGraceUsed = false, 1000L)
        val graceRes = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule(),
                poolUsage = exhaustedFirst,
                visiblePackages = setOf("com.android.chrome", "com.game.split"),
                lockedMembers = setOf("com.game.split"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 60_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 10_000L
            )
        )
        assertEquals(EnforcementAction.SAVE_GRACE_ACTIVE, graceRes.action)
        assertEquals("com.game.split", graceRes.triggeringPackage)

        val exhaustedUsedGrace = exhaustedFirst.copy(saveGraceUsed = true)
        val lockedRes = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule(),
                poolUsage = exhaustedUsedGrace,
                visiblePackages = setOf("com.android.chrome", "com.game.split"),
                lockedMembers = setOf("com.game.split"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 60_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 10_000L
            )
        )
        assertEquals(EnforcementAction.LOCKED_BUDGET_EXHAUSTED, lockedRes.action)
    }

    @Test
    fun gamingDomainPack_matchesSubdomainsAndUrls() {
        assertNotNull(GamingDomainPack.matchesGamingDomain("https://play.geforcenow.com/mall"))
        assertNotNull(GamingDomainPack.matchesGamingDomain("eu.poki.com"))
        assertNull(GamingDomainPack.matchesGamingDomain("https://developer.android.com/guide"))
    }
}
