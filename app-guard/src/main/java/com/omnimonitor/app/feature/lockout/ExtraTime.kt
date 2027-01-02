package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleEntity

/** What a parent can give on the lock screen. */
internal enum class ParentGrant(val addsMinutes: Int = 0, val appOnly: Boolean = false) {
    PARENT_MODE, THIS_APP, ADD_15(15), ADD_30(30), APP_15(15, appOnly = true), APP_30(30, appOnly = true), APP_15_PASS(15, appOnly = true), RESUME_GAMES, PASS_15
}

/** Extra minutes for today, added to the daily limit. The saved limit and tomorrow stay as they are. */
internal object ExtraTime {
    const val MAX_MINUTES = 120
    const val FULL = "Today already has the most extra time, 4 hours. A Quick Pass still works."

    data class Result(val addedMs: Long, val leftMs: Long) {
        val isFull: Boolean get() = addedMs < 60_000L
    }

    suspend fun add(context: Context, ruleId: String, minutes: Int, source: String, unlock: ParentUnlock? = null): Result {
        val dao = AppDatabase.getInstance(context).lockDao()
        val rule = dao.getRule(ruleId) ?: GameLockoutCoordinator.ensureDefaultGamesPool(context)
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val before = GrantsLedger.allowance(context, rule, nowUtc)
        val usedMs = UsageAccumulator.current(dao, rule.ruleId, before.cycleKey)?.usedMs ?: 0L
        val wanted = minutesToGrant(before, usedMs, minutes.coerceIn(1, MAX_MINUTES))
        GrantsLedger.addEarnedTime(context, rule, wanted, nowUtc, source)
        GameLockoutCoordinator.incrementGrantEpoch(context)
        val after = GrantsLedger.allowance(context, rule, nowUtc)
        val result = Result(left(after, usedMs) - left(before, usedMs), left(after, usedMs))
        if (!result.isFull) {
            ParentAuditTracker.onGranted(
                context, dao, ParentAuditTracker.EXTRA_TIME, "+${minutes}m for ${rule.displayName}", "+${minutes}m given", unlock, nowUtc
            )
        }
        return result
    }

    /**
     * More than the limit may be used already, for example after the limit was lowered during the day. Without making
     * up for that, "+15m" would give less than 15 minutes, or nothing.
     */
    internal fun minutesToGrant(allowance: RuleAllowance, usedMs: Long, minutes: Int): Int {
        val limitMs = allowance.baseBudgetMs + allowance.extraMinutes * 60_000L
        val overMs = (usedMs - limitMs).coerceAtLeast(0L)
        return minutes + ((overMs + 59_999L) / 60_000L).toInt()
    }

    private fun left(allowance: RuleAllowance, usedMs: Long) = (allowance.effectiveBudgetMs - usedMs).coerceAtLeast(0L)
}

/** Opens limited apps right now, also during Night Quiet, a break, study time or a parent's pause. */
internal suspend fun startQuickPass(context: Context, ruleId: String, minutes: Int, source: String, unlock: ParentUnlock? = null) {
    val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
    // A study sprint outranks a pass, so without this the pass would open nothing.
    GameLockoutCoordinator.stopStudySprint(context)
    val timer = if (minutes >= ALL_DAY_MINUTES) TimedPassAndFriction.createBreakGlassTimer(ruleId, nowUtc, source)
    else TimedPassAndFriction.createTimedPass(ruleId, minutes, nowUtc, source)
    GrantsLedger.startPass(context, timer)
    val length = if (minutes >= ALL_DAY_MINUTES) "All day" else "${minutes}m"
    ParentAuditTracker.onGranted(
        context, AppDatabase.getInstance(context).lockDao(), ParentAuditTracker.QUICK_PASS, length, "Quick Pass given", unlock, nowUtc
    )
    GameLockoutCoordinator.releaseAllLocks(context)
    GameLockoutCoordinator.tickEnforcement(context)
}

internal const val ALL_DAY_MINUTES = 24 * 60

/** Opens one app, in every limit it is in. Returns why it would not open now, and then nothing is given. */
internal suspend fun grantAppOnlyMinutes(
    context: Context,
    ruleId: String,
    packageName: String,
    minutes: Int,
    source: String,
    unlock: ParentUnlock? = null
): String? {
    val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
    // Unlike a Quick Pass, time for one app must not end a pause or a study sprint, which also hold the games.
    GameLockoutCoordinator.whatOutranksAppPass(context, packageName, ruleId, nowUtc)
        ?.let { return "Would not open it now: $it. A Quick Pass does." }
    val dao = AppDatabase.getInstance(context).lockDao()
    dao.upsertTimer(TimedPassAndFriction.createAppScopedPass(ruleId, packageName, minutes, nowUtc, source))
    val label = GameLockoutCoordinator.appPassLabel(context, packageName)
    ParentAuditTracker.onGranted(
        context, dao, ParentAuditTracker.EXTRA_TIME,
        "+${minutes}m ($label only)", "App-only extra time given", unlock, nowUtc, packageName
    )
    GameLockoutCoordinator.releaseAllLocks(context)
    GameLockoutCoordinator.tickEnforcement(context)
    return null
}

/** Gives what the parent chose. Call only after the code was right, or inside an owner session. */
internal suspend fun applyGrant(
    context: Context, ruleId: String, packageName: String, grant: ParentGrant, source: String,
    session: AdultSessionDuration = AdultSessionDuration.UNTIL_CLOSE, unlock: ParentUnlock? = null
): String? {
    when (grant) {
        ParentGrant.ADD_15, ParentGrant.ADD_30 -> {
            if (ExtraTime.add(context, ruleId, grant.addsMinutes, source, unlock).isFull) return ExtraTime.FULL
            GameLockoutCoordinator.releaseAllLocks(context)
            GameLockoutCoordinator.tickEnforcement(context)
        }
        ParentGrant.APP_15, ParentGrant.APP_30 ->
            grantAppOnlyMinutes(context, ruleId, packageName, grant.addsMinutes, source, unlock)?.let { return it }
        ParentGrant.APP_15_PASS -> {
            val dao = AppDatabase.getInstance(context).lockDao()
            val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
            dao.upsertTimer(TimedPassAndFriction.createAppScopedPass(ruleId, packageName, 15, nowUtc, source))
            val label = GameLockoutCoordinator.appPassLabel(context, packageName)
            ParentAuditTracker.onGranted(
                context, dao, ParentAuditTracker.QUICK_PASS,
                "15m ($label only)", "App-only Quick Pass given", unlock, nowUtc, packageName
            )
            GameLockoutCoordinator.releaseAllLocks(context)
            GameLockoutCoordinator.tickEnforcement(context)
        }
        ParentGrant.RESUME_GAMES -> {
            GrantsLedger.endLockNow(context, ruleId)
            GameLockoutCoordinator.incrementGrantEpoch(context)
            GameLockoutCoordinator.releaseAllLocks(context)
            GameLockoutCoordinator.tickEnforcement(context)
        }
        ParentGrant.PASS_15 -> startQuickPass(context, ruleId, 15, source, unlock)
        ParentGrant.PARENT_MODE -> ParentModeManager.startForOwner(context, unlock)
        ParentGrant.THIS_APP -> {
            SharedAppSessionManager.startAdultSession(context, packageName, session)
            ParentAuditTracker.onGranted(
                context, AppDatabase.getInstance(context).lockDao(), ParentAuditTracker.APP_ONLY_STARTED,
                GameLockoutCoordinator.getHumanAppLabel(context, packageName), "This App Only given", unlock,
                TrustedTimeClock.now(context = context).trustedUtcMs, packageName
            )
            GameLockoutCoordinator.releaseAllLocks(context)
        }
    }
    // The child was just let in, so the "time left" question would only stand in the way.
    if (grant != ParentGrant.PARENT_MODE) GameLaunchPromptManager.markAcknowledged(packageName)
    return null
}

/** The name of a rule for people. The main one is never called a "pool" on screen. */
internal val LockRuleEntity.displayName: String
    get() = if (ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID) "Games and limited apps" else name
