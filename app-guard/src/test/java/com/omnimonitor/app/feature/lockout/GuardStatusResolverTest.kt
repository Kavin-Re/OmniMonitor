package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class GuardStatusResolverTest {
    private val nowUtc = LocalDateTime.of(2027, 1, 1, 23, 30).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun rule(enabled: Boolean = true, budgetMin: Int = 60) = LockRuleEntity(
        ruleId = "games",
        name = "Games",
        isPoolRule = true,
        dailyBudgetMs = budgetMin * 60_000L,
        maxSessionMs = 30 * 60_000L,
        cooldownMinutes = 15,
        gapForgivenessMs = 90_000L,
        zoneId = "UTC",
        resetHour = 4,
        rolloverEnabled = false,
        enabled = enabled,
        strictMode = false,
        updatedAtUtc = 0L
    )

    private fun allowance(
        budgetMin: Int = 60,
        lockNowUntilUtc: Long? = null
    ) = RuleAllowance(
        cycleKey = "2027-01-01",
        baseBudgetMs = budgetMin * 60_000L,
        lockNowUntilUtc = lockNowUntilUtc
    )

    @Test
    fun resolve_followsExactPriorityOrder_andHandlesNightQuietWithUnspentTime() {
        val sleep = LockScheduleWindow("sleep", "Night Quiet", 23 * 60, 7 * 60, zoneId = "UTC", enabled = true)
        val study = LockScheduleWindow("study", "Study Time", 9 * 60, 12 * 60, zoneId = "UTC", enabled = true)
        val sprint = LockTimerEntity("sprint:games", "games", "*", 0, "STUDY_SPRINT", 0L, nowUtc + 600_000L, 0L, "runtime", true)
        val pass = LockTimerEntity("pass:games", "games", "*", 0, "PASS", 0L, nowUtc + 900_000L, 0L, "runtime", true)
        val cooldown = LockTimerEntity("cd:games", "games", "*", 0, "COOLDOWN", 0L, nowUtc + 300_000L, 0L, "runtime", true)

        // Disabled rule wins over everything.
        assertEquals(
            GuardStatus.Paused,
            GuardStatusResolver.resolve(rule(enabled = false), allowance(), 0L, listOf(pass), listOf(sleep), true, nowUtc + 1000L, nowUtc)
        )
        // Parent Mode beats lockNow, sprint, pass, and Night Quiet.
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(lockNowUntilUtc = nowUtc + 5000L), 0L, listOf(sprint, pass), listOf(sleep), true, nowUtc + 1000L, nowUtc) is GuardStatus.ParentMode
        )
        // LockedByParent beats pass & sprint.
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(lockNowUntilUtc = nowUtc + 5000L), 0L, listOf(sprint, pass), listOf(sleep), false, null, nowUtc) is GuardStatus.LockedByParent
        )
        // StudySprint beats Pass & Night Quiet.
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(), 0L, listOf(sprint, pass), listOf(sleep), false, null, nowUtc) is GuardStatus.StudySprint
        )
        // Pass beats Night Quiet.
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(), 0L, listOf(pass), listOf(sleep), false, null, nowUtc) is GuardStatus.Pass
        )
        // Night Quiet beats unspent budget (25m left at 23:30).
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(), 35 * 60_000L, emptyList(), listOf(sleep, study), false, null, nowUtc) is GuardStatus.NightQuiet
        )
        // Break beats unspent budget.
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(), 10 * 60_000L, listOf(cooldown), emptyList(), false, null, nowUtc) is GuardStatus.Break
        )
        // Exhausted when usedMs >= budget.
        assertTrue(
            GuardStatusResolver.resolve(rule(), allowance(), 60 * 60_000L, emptyList(), emptyList(), false, null, nowUtc) is GuardStatus.Exhausted
        )
        // Available with remaining ms.
        val avail = GuardStatusResolver.resolve(rule(), allowance(), 35 * 60_000L, emptyList(), emptyList(), false, null, nowUtc)
        assertTrue(avail is GuardStatus.Available && avail.leftMs == 25 * 60_000L)
    }
}
