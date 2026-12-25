package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreakAndBackupTest {
    @Test
    fun focusStreak_countsConsecutiveDaysUnderBudget() {
        val usages = listOf(
            LockPoolUsageEntity("g", "2026-12-24_H4_UTC", "*", -1, 1_200_000L, false, 1L), // 20m / 60m -> +40m saved
            LockPoolUsageEntity("g", "2026-12-23_H4_UTC", "*", -1, 1_800_000L, false, 1L), // 30m / 60m -> +30m saved
            LockPoolUsageEntity("g", "2026-12-22_H4_UTC", "*", -1, 4_200_000L, false, 1L)  // 70m > 60m -> breaks streak
        )
        val streak = FocusStreakTracker.compute(usages, 3_600_000L)
        assertEquals(2, streak.streakDays)
        assertEquals(70L, streak.totalMinutesSaved)
    }

    @Test
    fun ruleBackupImport_rejectsLooseningWithoutAuth() {
        val active = LockRuleEntity("g", "Games", true, 1_800_000L, 0L, 0, 0L, "UTC", 4, false, true, false, 1000L)
        val looserBackup = LockRuleBackup.exportRules(listOf(active.copy(dailyBudgetMs = 7_200_000L)))

        val denied = LockRuleBackup.authorizeImport(listOf(active), looserBackup, authGranted = false)
        assertTrue(denied is PolicyMutationResult.Denied)

        val allowed = LockRuleBackup.authorizeImport(listOf(active), looserBackup, authGranted = true)
        assertTrue(allowed is PolicyMutationResult.Allowed)
    }

    @Test
    fun ruleBackup_rejectsOutOfBoundsAndSanitizesNewlines() {
        val active = LockRuleEntity("g", "Games\nEvil", true, 1_800_000L, 0L, 0, 0L, "UTC", 4, false, true, false, 1000L)
        val exported = LockRuleBackup.exportRules(listOf(active))
        val parsed = LockRuleBackup.parseRules(exported)
        assertEquals(1, parsed.size)
        assertEquals("Games Evil", parsed[0].name)

        val negativeBudget = exported.replace("1800000", "-500")
        assertTrue(LockRuleBackup.authorizeImport(listOf(active), negativeBudget, authGranted = true) is PolicyMutationResult.Denied)

        val badZone = exported.replace("|UTC|", "|Mars/Olympus|")
        assertTrue(LockRuleBackup.authorizeImport(listOf(active), badZone, authGranted = true) is PolicyMutationResult.Denied)
    }
}
