package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity

data class FocusStreakSummary(
    val streakDays: Int,
    val totalMinutesSaved: Long
)

object FocusStreakTracker {
    fun compute(dailyUsagesDesc: List<LockPoolUsageEntity>, dailyBudgetMs: Long): FocusStreakSummary {
        if (dailyUsagesDesc.isEmpty()) return FocusStreakSummary(0, 0L)
        var streak = 0
        var savedMs = 0L
        for (u in dailyUsagesDesc.sortedByDescending { it.cycleKey }) {
            if (u.usedMs <= dailyBudgetMs) {
                streak++
                savedMs += (dailyBudgetMs - u.usedMs).coerceAtLeast(0L)
            } else {
                break
            }
        }
        return FocusStreakSummary(streakDays = streak, totalMinutesSaved = savedMs / 60_000L)
    }
}
