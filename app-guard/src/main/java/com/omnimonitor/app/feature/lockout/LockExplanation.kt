package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Why a rule locks an app now. [untilUtc] is null when only a change to the rule ends it. */
data class LockExplanation(
    val ruleName: String,
    val cause: String,
    val untilUtc: Long?,
    /** False while something else than the used-up time keeps the app closed, such as Night Quiet. */
    val opensWithExtraTime: Boolean = false
) {
    fun opensAgain(nowUtc: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (untilUtc == null) return "A parent can open it again."
        val now = Instant.ofEpochMilli(nowUtc).atZone(zone).toLocalDate()
        val until = Instant.ofEpochMilli(untilUtc).atZone(zone)
        val time = until.format(DateTimeFormatter.ofPattern("HH:mm"))
        return when (until.toLocalDate()) {
            now -> "Opens again today at $time."
            now.plusDays(1) -> "Opens again tomorrow at $time."
            else -> "Opens again on ${until.format(DateTimeFormatter.ofPattern("d MMM"))} at $time."
        }
    }

    companion object {
        suspend fun load(context: Context, ruleId: String, nowUtc: Long): LockExplanation? {
            val dao = AppDatabase.getInstance(context).lockDao()
            val rule = dao.getRule(ruleId) ?: return null
            val allowance = GrantsLedger.allowance(context, rule, nowUtc)
            return explain(
                rule = rule,
                allowance = allowance,
                usedMs = UsageAccumulator.current(dao, ruleId, allowance.cycleKey)?.usedMs ?: 0L,
                timers = dao.getActiveTimers().filter { it.ruleId == ruleId },
                schedules = listOf(GameLockoutCoordinator.sleepSchedule, GameLockoutCoordinator.studySchedule),
                nowUtc = nowUtc
            )
        }

        /** When several limits apply, the one that ends last decides when the app opens again. */
        internal fun explain(
            rule: LockRuleEntity,
            allowance: RuleAllowance,
            usedMs: Long,
            timers: List<LockTimerEntity>,
            schedules: List<LockScheduleWindow>,
            nowUtc: Long
        ): LockExplanation? {
            val causes = buildList {
                allowance.lockNowUntilUtc?.let { add(LockExplanation(rule.displayName, "Paused by a parent", it)) }
                for (timer in timers.filter { it.expiresAtUtc > nowUtc }) {
                    when (timer.timerType) {
                        "STUDY_SPRINT" -> add(LockExplanation(rule.displayName, "Study time", timer.expiresAtUtc))
                        "COOLDOWN" -> add(LockExplanation(rule.displayName, "Time for a short break", timer.expiresAtUtc))
                    }
                }
                for (window in schedules.filter { ScheduleAndBurstEngine.isWithinSchedule(it, nowUtc) }) {
                    add(LockExplanation(rule.displayName, window.name, endOf(window, nowUtc)))
                }
                val onlyTimeIsMissing = isEmpty()
                if (usedMs >= allowance.effectiveBudgetMs) {
                    val minutes = allowance.effectiveBudgetMs / 60_000L
                    val cause = if (minutes == 0L) "No play time is planned" else if (minutes == 1L) "Today's 1 minute is used up" else "Today's $minutes minutes are used up"
                    add(LockExplanation(rule.displayName, cause, WeekendPool.nextPlayUtcMs(rule, nowUtc, allowance.holidayGraceMinutes), onlyTimeIsMissing))
                }
            }
            return causes.maxByOrNull { it.untilUtc ?: Long.MAX_VALUE }
        }

        private fun endOf(window: LockScheduleWindow, nowUtc: Long): Long {
            val zone = runCatching { ZoneId.of(window.zoneId) }.getOrElse { ZoneId.of("UTC") }
            val now = Instant.ofEpochMilli(nowUtc).atZone(zone)
            val end = LocalTime.ofSecondOfDay(window.endMinuteOfDay * 60L)
            val today: LocalDate = now.toLocalDate()
            val day = if (now.toLocalTime() < end) today else today.plusDays(1)
            return day.atTime(end).atZone(zone).toInstant().toEpochMilli()
        }
    }
}
