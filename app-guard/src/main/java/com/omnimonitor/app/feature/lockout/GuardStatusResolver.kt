package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Single source of truth for OmniGuard's current focus/lockout status across
 * the Home Screen Widget, Quick Settings Tile, and Coordinator refresh key.
 */
sealed interface GuardStatus {
    val untilUtc: Long?

    data object Paused : GuardStatus {
        override val untilUtc: Long? = null
    }

    data class ParentMode(override val untilUtc: Long?) : GuardStatus
    data class LockedByParent(override val untilUtc: Long?) : GuardStatus
    data class StudySprint(override val untilUtc: Long) : GuardStatus
    data class Pass(override val untilUtc: Long) : GuardStatus
    data class NightQuiet(override val untilUtc: Long) : GuardStatus
    data class Study(override val untilUtc: Long) : GuardStatus
    data class Break(override val untilUtc: Long) : GuardStatus
    data class SaveGrace(val leftMs: Long) : GuardStatus {
        override val untilUtc: Long? = null
    }
    /** [nonePlanned]: today has no play time at all, so nothing was used up. */
    data class Exhausted(override val untilUtc: Long?, val nonePlanned: Boolean = false) : GuardStatus
    data class Available(val leftMs: Long) : GuardStatus {
        override val untilUtc: Long? = null
    }
}

/** What the widget and the Overview say. */
fun GuardStatus.headline(): String {
    fun clock(utc: Long) = GuardStatusResolver.formatUntilClock(utc)
    fun time(ms: Long) = formatUsageDuration(ms)
    return when (this) {
        GuardStatus.Paused -> "Limit is paused"
        is GuardStatus.ParentMode -> "Parent Mode on"
        is GuardStatus.LockedByParent -> "Paused by a parent"
        is GuardStatus.StudySprint -> "Study sprint until ${clock(untilUtc)}"
        is GuardStatus.Pass -> "Pass active until ${clock(untilUtc)}"
        is GuardStatus.NightQuiet -> "Night Quiet until ${clock(untilUtc)}"
        is GuardStatus.Study -> "Study time until ${clock(untilUtc)}"
        is GuardStatus.Break -> "Break until ${clock(untilUtc)}"
        is GuardStatus.SaveGrace -> "${time(leftMs)} left to save"
        is GuardStatus.Exhausted -> if (nonePlanned) "No play time is planned" else "No time left today"
        is GuardStatus.Available -> "${time(leftMs)} left"
    }
}

object GuardStatusResolver {
    suspend fun load(
        context: Context,
        nowUtc: Long = TrustedTimeClock.now(context = context).trustedUtcMs,
        nowElapsedMs: Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
    ): Triple<GuardStatus, LockRuleEntity, Long> {
        val dao = AppDatabase.getInstance(context).lockDao()
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
        val allowance = GrantsLedger.allowance(context, rule, nowUtc)
        val usage = UsageAccumulator.current(dao, rule.ruleId, allowance.cycleKey)
        val usedMs = usage?.usedMs ?: 0L
        val timers = dao.getActiveTimers().filter { it.ruleId == rule.ruleId }
        val isParentMode = ParentModeManager.isActive(context, nowElapsedMs)
        val parentModeUntil = ParentModeManager.expiresAtUtc(context, nowUtc, nowElapsedMs)
        val schedules = listOf(GameLockoutCoordinator.sleepSchedule, GameLockoutCoordinator.studySchedule)
        val status = resolve(
            rule = rule,
            allowance = allowance,
            usedMs = usedMs,
            timers = timers,
            schedules = schedules,
            isParentMode = isParentMode,
            parentModeUntilUtc = parentModeUntil,
            nowUtc = nowUtc,
            usage = usage
        )
        return Triple(status, rule, usedMs)
    }

    fun resolve(
        rule: LockRuleEntity,
        allowance: RuleAllowance,
        usedMs: Long,
        timers: List<LockTimerEntity>,
        schedules: List<LockScheduleWindow>,
        isParentMode: Boolean,
        parentModeUntilUtc: Long?,
        nowUtc: Long,
        usage: LockPoolUsageEntity? = null
    ): GuardStatus {
        if (!rule.enabled) return GuardStatus.Paused
        if (isParentMode) return GuardStatus.ParentMode(parentModeUntilUtc)
        if (allowance.lockNow) return GuardStatus.LockedByParent(allowance.lockNowUntilUtc)

        val validTimers = timers.filter { it.expiresAtUtc > nowUtc }
        validTimers.filter { it.timerType == "STUDY_SPRINT" }
            .maxByOrNull { it.expiresAtUtc }
            ?.let { return GuardStatus.StudySprint(it.expiresAtUtc) }

        validTimers.filter { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" }
            .maxByOrNull { it.expiresAtUtc }
            ?.let { return GuardStatus.Pass(it.expiresAtUtc) }

        val activeWindows = schedules.filter { ScheduleAndBurstEngine.isWithinSchedule(it, nowUtc) }
        val sleep = activeWindows.firstOrNull { it.name.contains("Quiet", ignoreCase = true) || it.name.contains("Sleep", ignoreCase = true) }
        if (sleep != null) return GuardStatus.NightQuiet(endOf(sleep, nowUtc))

        val study = activeWindows.firstOrNull()
        if (study != null) return GuardStatus.Study(endOf(study, nowUtc))

        validTimers.filter { it.timerType == "COOLDOWN" }
            .maxByOrNull { it.expiresAtUtc }
            ?.let { return GuardStatus.Break(it.expiresAtUtc) }

        val leftMs = allowance.remainingMs(usedMs)
        if (leftMs <= 0L) {
            val toSaveMs = if (usage == null) 0L else SaveGrace.leftMs(usage, usedMs, allowance.effectiveBudgetMs)
            if (toSaveMs > 0L) return GuardStatus.SaveGrace(toSaveMs)
            return GuardStatus.Exhausted(
                WeekendPool.nextPlayUtcMs(rule, nowUtc, allowance.holidayGraceMinutes),
                nonePlanned = allowance.effectiveBudgetMs <= 0L
            )
        }
        return GuardStatus.Available(leftMs)
    }

    fun formatUntilClock(untilUtc: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(untilUtc).atZone(zone).format(DateTimeFormatter.ofPattern("H:mm"))

    private fun endOf(window: LockScheduleWindow, nowUtc: Long): Long {
        val zone = runCatching { ZoneId.of(window.zoneId) }.getOrElse { ZoneId.of("UTC") }
        val now = Instant.ofEpochMilli(nowUtc).atZone(zone)
        val end = LocalTime.ofSecondOfDay(window.endMinuteOfDay * 60L)
        val today: LocalDate = now.toLocalDate()
        val day = if (now.toLocalTime() < end) today else today.plusDays(1)
        return day.atTime(end).atZone(zone).toInstant().toEpochMilli()
    }
}
