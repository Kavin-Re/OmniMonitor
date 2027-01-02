package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockGrantEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What one rule allows in the current cycle, after every grant. All screens and the tick read this. */
data class RuleAllowance(
    val cycleKey: String,
    val baseBudgetMs: Long,
    val holidayGraceMinutes: Int = 0,
    /** Earned, borrowed and repaid minutes of this cycle. Negative after borrowing the day before. */
    val adjustmentMinutes: Int = 0,
    val borrowedThisCycle: Boolean = false,
    /** When a parent's "Lock now" ends, or null when there is none. */
    val lockNowUntilUtc: Long? = null
) {
    val lockNow: Boolean get() = lockNowUntilUtc != null
    val extraMinutes: Int get() = holidayGraceMinutes + adjustmentMinutes
    val effectiveBudgetMs: Long get() = (baseBudgetMs + extraMinutes * 60_000L).coerceAtLeast(0L)
    fun remainingMs(usedMs: Long): Long = if (lockNow) 0L else (effectiveBudgetMs - usedMs).coerceAtLeast(0L)
}

/**
 * The single place that changes how much time a rule allows without touching its saved budget.
 * Order of priority: lock now, then a pass, then the schedule, then the budget plus these grants.
 */
object GrantsLedger {
    const val TYPE_LOCK_NOW = "LOCK_NOW"
    const val TYPE_HOLIDAY_GRACE = "HOLIDAY_GRACE"
    const val TYPE_EARNED = "EARNED"
    const val TYPE_BORROW = "BORROW"
    const val TYPE_REPAY = "REPAY"

    const val HOLIDAY_GRACE_DAYS = 14
    private const val MAX_HOLIDAY_MINUTES = 240
    private const val MAX_ADJUSTMENT_MINUTES = 240
    private const val DAY_MS = 86_400_000L

    private const val LEGACY_PREFS = "omnimonitor_parent_child"
    /** Looking through these preferences on every tick would copy all of them. */
    private const val KEY_LEGACY_IMPORTED = "legacy_grants_imported"
    private val importLock = Mutex()

    private fun grants(context: Context) = AppDatabase.getInstance(context).grantDao()

    suspend fun allowance(context: Context, rule: LockRuleEntity, nowUtc: Long): RuleAllowance {
        importLegacyPrefs(context, rule, nowUtc)
        val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
        return resolve(rule, cycleKey, grants(context).getLive(rule.ruleId, nowUtc))
    }

    internal fun resolve(rule: LockRuleEntity, cycleKey: String, live: List<LockGrantEntity>): RuleAllowance {
        val today = live.filter { it.cycleKey == cycleKey }
        return RuleAllowance(
            cycleKey = cycleKey,
            baseBudgetMs = WeekendPool.plannedBudgetMs(rule, cycleKey),
            holidayGraceMinutes = live.filter { it.type == TYPE_HOLIDAY_GRACE }
                .maxOfOrNull { it.minutes }?.coerceIn(0, MAX_HOLIDAY_MINUTES) ?: 0,
            adjustmentMinutes = today.filter { it.type == TYPE_EARNED || it.type == TYPE_BORROW || it.type == TYPE_REPAY }
                .sumOf { it.minutes }.coerceIn(-MAX_ADJUSTMENT_MINUTES, MAX_ADJUSTMENT_MINUTES),
            borrowedThisCycle = today.any { it.type == TYPE_BORROW },
            lockNowUntilUtc = live.filter { it.type == TYPE_LOCK_NOW }.maxOfOrNull { it.expiresAtUtc }
        )
    }

    /** Ends every pass and locks the rule for [minutes], or until the next daily reset when it is 0. Returns the end time. */
    suspend fun lockNow(context: Context, rule: LockRuleEntity, minutes: Int, nowUtc: Long, source: String): Long {
        val until = if (minutes > 0) {
            nowUtc + minutes * 60_000L
        } else {
            LockPolicyEngine.nextResetUtcMs(nowUtc, rule.zoneId, rule.resetHour)
        }
        grants(context).startLockNow(
            LockGrantEntity("${rule.ruleId}:$TYPE_LOCK_NOW", rule.ruleId, TYPE_LOCK_NOW, minutes, null, nowUtc, until, source)
        )
        endAppPasses(context, rule.ruleId)
        return until
    }

    /** Time for one app opens it in all its limits, so it may have been given from another limit than this one. */
    private suspend fun endAppPasses(context: Context, ruleId: String) {
        val dao = AppDatabase.getInstance(context).lockDao()
        val held = dao.getMembersForRule(ruleId).filter { !it.excluded }
            .mapTo(mutableSetOf()) { GameLockoutCoordinator.appPassKey(it.packageName) }
        dao.getActiveTimers().filter { timer ->
            timer.timerType == "APP_PASS" && (
                GameLockoutCoordinator.appPassKey(timer.packageName) in held ||
                    // Websites belong to the daily limit without being in its list.
                    ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID && timer.packageName.startsWith("webgame:")
                )
        }.forEach { dao.deactivateTimer(it.timerKey) }
    }

    /** A parent's pauses that were on at [sinceUtc] or later, also when they are over now. */
    internal suspend fun pausesSince(context: Context, ruleId: String, sinceUtc: Long): List<LockGrantEntity> =
        grants(context).getSince(ruleId, TYPE_LOCK_NOW, sinceUtc)

    suspend fun endLockNow(context: Context, ruleId: String) = grants(context).endType(ruleId, TYPE_LOCK_NOW)

    /** Starts a pass. Whoever may grant one may also end "Lock now", so this clears it. */
    suspend fun startPass(context: Context, timer: LockTimerEntity) = grants(context).startPass(timer, TYPE_LOCK_NOW)

    suspend fun addEarnedTime(context: Context, rule: LockRuleEntity, minutes: Int, nowUtc: Long, source: String) {
        val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
        grants(context).upsert(
            LockGrantEntity(
                grantId = "${rule.ruleId}:$TYPE_EARNED:${java.util.UUID.randomUUID()}",
                ruleId = rule.ruleId, type = TYPE_EARNED, minutes = minutes, cycleKey = cycleKey,
                startsAtUtc = nowUtc,
                expiresAtUtc = LockPolicyEngine.nextResetUtcMs(nowUtc, rule.zoneId, rule.resetHour),
                source = source
            )
        )
    }

    /** Sets the extra minutes per day for the next [HOLIDAY_GRACE_DAYS] days, or ends them when [minutes] is 0. */
    suspend fun setHolidayGrace(context: Context, rule: LockRuleEntity, minutes: Int, nowUtc: Long, source: String) {
        importLegacyPrefs(context, rule, nowUtc)
        grants(context).endType(rule.ruleId, TYPE_HOLIDAY_GRACE)
        if (minutes <= 0) return
        grants(context).upsert(holidayGrace(rule, minutes, nowUtc, source))
    }

    private fun holidayGrace(rule: LockRuleEntity, minutes: Int, nowUtc: Long, source: String) = LockGrantEntity(
        "${rule.ruleId}:$TYPE_HOLIDAY_GRACE", rule.ruleId, TYPE_HOLIDAY_GRACE,
        minutes.coerceIn(0, MAX_HOLIDAY_MINUTES), null, nowUtc, nowUtc + HOLIDAY_GRACE_DAYS * DAY_MS, source
    )

    /** Moves up to 30 minutes from tomorrow to today, once per cycle. Returns false when already done. */
    suspend fun borrowFromTomorrow(context: Context, rule: LockRuleEntity, minutes: Int, nowUtc: Long): Boolean {
        importLegacyPrefs(context, rule, nowUtc)
        val safeMin = minutes.coerceIn(5, 30)
        val today = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
        val tomorrowStart = LockPolicyEngine.nextResetUtcMs(nowUtc, rule.zoneId, rule.resetHour)
        val tomorrow = LockPolicyEngine.computeCycleKey(tomorrowStart, rule.zoneId, rule.resetHour)
        val tomorrowEnd = LockPolicyEngine.nextResetUtcMs(tomorrowStart, rule.zoneId, rule.resetHour)
        // A day without play lends nothing, and nobody can borrow their way into one.
        if (WeekendPool.plannedBudgetMs(rule, today) <= 0L || WeekendPool.plannedBudgetMs(rule, tomorrow) <= 0L) return false
        return grants(context).insertPairOnce(
            cycleGrant(rule, TYPE_BORROW, safeMin, today, nowUtc, tomorrowStart),
            cycleGrant(rule, TYPE_REPAY, -safeMin, tomorrow, nowUtc, tomorrowEnd)
        )
    }

    private fun cycleGrant(
        rule: LockRuleEntity, type: String, minutes: Int, cycleKey: String, nowUtc: Long, expiresAtUtc: Long
    ) = LockGrantEntity(
        "${rule.ruleId}:$type:$cycleKey", rule.ruleId, type, minutes, cycleKey, nowUtc, expiresAtUtc, "child"
    )

    /** Older versions kept these in preferences, with no end date. Moves them in once. */
    private suspend fun importLegacyPrefs(context: Context, rule: LockRuleEntity, nowUtc: Long) {
        if (rule.ruleId != GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID) return
        val prefs = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LEGACY_IMPORTED, false)) return
        fun hasLegacy() = prefs.contains("holiday_grace_min") || prefs.contains("borrowed_from_cycle") ||
            prefs.all.keys.any { it.startsWith("adj_min_") }
        if (!hasLegacy()) {
            prefs.edit().putBoolean(KEY_LEGACY_IMPORTED, true).apply()
            return
        }
        importLock.withLock {
            if (!hasLegacy()) return
            val dao = grants(context)
            val grace = prefs.getInt("holiday_grace_min", 0)
            if (grace > 0) dao.upsert(holidayGrace(rule, grace, nowUtc, "imported"))
            val today = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
            val todayEnd = LockPolicyEngine.nextResetUtcMs(nowUtc, rule.zoneId, rule.resetHour)
            val tomorrow = LockPolicyEngine.computeCycleKey(todayEnd, rule.zoneId, rule.resetHour)
            val tomorrowEnd = LockPolicyEngine.nextResetUtcMs(todayEnd, rule.zoneId, rule.resetHour)
            val edit = prefs.edit().putBoolean(KEY_LEGACY_IMPORTED, true).remove("holiday_grace_min").remove("borrowed_from_cycle")
            for ((key, value) in prefs.all) {
                if (!key.startsWith("adj_min_")) continue
                edit.remove(key)
                val minutes = value as? Int ?: continue
                val cycleKey = key.removePrefix("adj_min_")
                val end = when (cycleKey) {
                    today -> todayEnd
                    tomorrow -> tomorrowEnd
                    else -> continue
                }
                dao.upsert(cycleGrant(rule, if (minutes > 0) TYPE_BORROW else TYPE_REPAY, minutes, cycleKey, nowUtc, end))
            }
            edit.commit()
        }
    }

    suspend fun prune(context: Context, beforeUtc: Long) = grants(context).deleteExpiredBefore(beforeUtc)
}
