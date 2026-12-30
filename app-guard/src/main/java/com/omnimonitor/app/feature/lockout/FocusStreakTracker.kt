package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity

data class FocusStreakSummary(
    val streakDays: Int,
    val totalMinutesSaved: Long
)

object FocusStreakTracker {
    fun compute(
        dailyUsagesDesc: List<LockPoolUsageEntity>,
        dailyBudgetMs: Long,
        currentCycleKey: String? = java.time.LocalDate.now().toString()
    ): FocusStreakSummary {
        // Exclude today's still-in-progress cycle so an incomplete morning isn't counted as a full streak day.
        val completed = dailyUsagesDesc
            .filter { currentCycleKey == null || it.cycleKey < currentCycleKey }
            .sortedByDescending { it.cycleKey }
        if (completed.isEmpty()) return FocusStreakSummary(0, 0L)
        var streak = 0
        var savedMs = 0L
        var prevDate: java.time.LocalDate? = null
        for (u in completed) {
            val date = runCatching { java.time.LocalDate.parse(u.cycleKey) }.getOrNull()
            if (prevDate != null && date != null) {
                val gapDays = java.time.temporal.ChronoUnit.DAYS.between(date, prevDate)
                if (gapDays > 1L) {
                    // Missing intermediate days had 0 usage (within budget) when tracking was active.
                    val missingDays = (gapDays - 1L).toInt().coerceAtMost(30)
                    streak += missingDays
                    savedMs += missingDays * dailyBudgetMs.coerceAtLeast(0L)
                }
            }
            if (u.usedMs <= dailyBudgetMs) {
                streak++
                savedMs += (dailyBudgetMs - u.usedMs).coerceAtLeast(0L)
                if (date != null) prevDate = date
            } else {
                break
            }
        }
        return FocusStreakSummary(streakDays = streak, totalMinutesSaved = savedMs / 60_000L)
    }
}
