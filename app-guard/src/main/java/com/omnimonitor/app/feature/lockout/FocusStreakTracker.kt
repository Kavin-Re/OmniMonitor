package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity

data class FocusStreakSummary(
    val streakDays: Int,
    val totalMinutesSaved: Long
)

/** What one rule has used in its current cycle, and its streak over the cycles before. */
data class RuleUsageSummary(val today: LockPoolUsageEntity?, val recent: List<LockPoolUsageEntity>, val streak: FocusStreakSummary)

object FocusStreakTracker {
    suspend fun load(dao: LockDao, rule: LockRuleEntity, nowUtc: Long): RuleUsageSummary {
        val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
        val recent = dao.getRecentPoolUsages(rule.ruleId, 30)
        return RuleUsageSummary(
            today = recent.firstOrNull { it.cycleKey == cycleKey },
            recent = recent,
            streak = compute(recent, rule.dailyBudgetMs, currentCycleKey = cycleKey)
        )
    }

    fun compute(
        dailyUsagesDesc: List<LockPoolUsageEntity>,
        dailyBudgetMs: Long,
        currentCycleKey: String? = java.time.LocalDate.now().toString()
    ): FocusStreakSummary {
        // A cycle key starts with its date, followed by the reset hour and time zone.
        // Exclude today's still-in-progress cycle so an incomplete morning isn't counted as a full streak day.
        val completed = dailyUsagesDesc
            .filter { currentCycleKey == null || it.cycleKey.take(10) < currentCycleKey.take(10) }
            .sortedByDescending { it.cycleKey }
        if (completed.isEmpty()) return FocusStreakSummary(0, 0L)
        var streak = 0
        var savedMs = 0L
        var prevDate: java.time.LocalDate? = null
        for (u in completed) {
            val date = runCatching { java.time.LocalDate.parse(u.cycleKey.take(10)) }.getOrNull()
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
