package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockRuleEntity
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * The Weekend-Only Pool: no play from Monday to Friday, [SATURDAY_MINUTES] on Saturday and [SUNDAY_MINUTES] on Sunday.
 * A day is a cycle, so the hours before the daily reset still belong to the day before.
 */
object WeekendPool {
    const val SATURDAY_MINUTES = 45
    const val SUNDAY_MINUTES = 90
    const val SUMMARY = "Mon–Fri no play • Sat ${SATURDAY_MINUTES}m • Sun ${SUNDAY_MINUTES}m"

    fun minutesOn(day: DayOfWeek): Int = when (day) {
        DayOfWeek.SATURDAY -> SATURDAY_MINUTES
        DayOfWeek.SUNDAY -> SUNDAY_MINUTES
        else -> 0
    }

    /** What the rule plans for the cycle, before extra time. */
    fun plannedBudgetMs(rule: LockRuleEntity, cycleKey: String): Long {
        if (!rule.weekendOnly) return rule.dailyBudgetMs
        // A key that cannot be read must not open anything.
        val day = runCatching { LocalDate.parse(cycleKey.take(10)).dayOfWeek }.getOrNull() ?: return 0L
        return minutesOn(day) * 60_000L
    }

    /** The next daily reset that brings play time, or null when no day has any. */
    fun nextPlayUtcMs(rule: LockRuleEntity, nowUtc: Long, holidayGraceMinutes: Int = 0): Long? {
        var at = nowUtc
        repeat(7) {
            at = LockPolicyEngine.nextResetUtcMs(at, rule.zoneId, rule.resetHour)
            val key = LockPolicyEngine.computeCycleKey(at, rule.zoneId, rule.resetHour)
            if (plannedBudgetMs(rule, key) + holidayGraceMinutes * 60_000L > 0L) return at
        }
        return null
    }

    fun describe(rule: LockRuleEntity): String = if (rule.weekendOnly) SUMMARY else "${rule.dailyBudgetMs / 60_000L} min a day"
}
