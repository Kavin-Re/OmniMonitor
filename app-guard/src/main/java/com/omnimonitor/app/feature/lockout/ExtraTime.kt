package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleEntity

/** What one code can give on the lock screen. */
internal enum class ParentGrant(val chip: String, val button: String, val addsMinutes: Int = 0) {
    ADD_15("+15m today", "Add 15 Minutes", 15),
    ADD_30("+30m today", "Add 30 Minutes", 30),
    PASS_15("15m Quick Pass", "Start 15m Quick Pass"),
    PARENT_MODE("Parent Mode", PARENT_MODE_START_LABEL),
    THIS_APP("Only this app", "Open Only This App");

    /** What happens after the tap, said before it. */
    val effect: String
        get() = when (this) {
            ADD_15, ADD_30 -> "Adds $addsMinutes minutes to today's time. Tomorrow's limit stays the same."
            PASS_15 -> "Opens limited apps right now for 15 minutes, even during Night Quiet or a break."
            PARENT_MODE -> "For you, not for the child. Pauses all limits. ${ParentModeManager.HOW_IT_ENDS}"
            THIS_APP -> "For you. Opens only this app, and its time is not counted. It also ends when the screen turns off."
        }
}

/** Extra minutes for today, added to the daily limit. The saved limit and tomorrow stay as they are. */
internal object ExtraTime {
    const val MAX_MINUTES = 120
    const val FULL = "Today already has the most extra time, 4 hours. A Quick Pass still works."

    data class Result(val addedMs: Long, val leftMs: Long) {
        val isFull: Boolean get() = addedMs < 60_000L
    }

    suspend fun add(context: Context, ruleId: String, minutes: Int, source: String): Result {
        val dao = AppDatabase.getInstance(context).lockDao()
        val rule = dao.getRule(ruleId) ?: GameLockoutCoordinator.ensureDefaultGamesPool(context)
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val before = GrantsLedger.allowance(context, rule, nowUtc)
        val usedMs = UsageAccumulator.current(dao, rule.ruleId, before.cycleKey)?.usedMs ?: 0L
        val wanted = minutesToGrant(before, usedMs, minutes.coerceIn(1, MAX_MINUTES))
        GrantsLedger.addEarnedTime(context, rule, wanted, nowUtc, source)
        GameLockoutCoordinator.incrementGrantEpoch(context)
        val after = GrantsLedger.allowance(context, rule, nowUtc)
        OwnerAuth.recordEvent(dao, "EXTRA_TIME_ADDED", "+${minutes}m for ${rule.name} ($source)", nowUtc)
        return Result(left(after, usedMs) - left(before, usedMs), left(after, usedMs))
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
internal suspend fun startQuickPass(context: Context, ruleId: String, minutes: Int, source: String) {
    val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
    // A study sprint outranks a pass, so without this the pass would open nothing.
    GameLockoutCoordinator.stopStudySprint(context)
    val timer = if (minutes >= ALL_DAY_MINUTES) TimedPassAndFriction.createBreakGlassTimer(ruleId, nowUtc, source)
    else TimedPassAndFriction.createTimedPass(ruleId, minutes, nowUtc, source)
    GrantsLedger.startPass(context, timer)
    GameLockoutCoordinator.releaseAllLocks(context)
    GameLockoutCoordinator.tickEnforcement(context)
}

internal const val ALL_DAY_MINUTES = 24 * 60

/** Gives what the parent chose. Call only after the code was right, or inside an owner session. */
internal suspend fun applyGrant(
    context: Context, ruleId: String, packageName: String, grant: ParentGrant, source: String,
    session: AdultSessionDuration = AdultSessionDuration.UNTIL_CLOSE
): String? {
    when (grant) {
        ParentGrant.ADD_15, ParentGrant.ADD_30 -> {
            if (ExtraTime.add(context, ruleId, grant.addsMinutes, source).isFull) return ExtraTime.FULL
            GameLockoutCoordinator.releaseAllLocks(context)
            GameLockoutCoordinator.tickEnforcement(context)
        }
        ParentGrant.PASS_15 -> startQuickPass(context, ruleId, 15, source)
        ParentGrant.PARENT_MODE -> ParentModeManager.startForOwner(context, source)
        ParentGrant.THIS_APP -> {
            SharedAppSessionManager.startAdultSession(context, packageName, session)
            GameLockoutCoordinator.releaseAllLocks(context)
        }
    }
    // The child was just let in, so the "time left" question would only stand in the way.
    if (grant != ParentGrant.PARENT_MODE) GameLaunchPromptManager.markAcknowledged(packageName)
    return null
}

/** Checks the code once and gives what was chosen. */
internal suspend fun grantWithCode(
    context: Context, ruleId: String, packageName: String, code: String, grant: ParentGrant, source: String,
    session: AdultSessionDuration = AdultSessionDuration.UNTIL_CLOSE
): TotpChallengeOutcome {
    if (grant == ParentGrant.PARENT_MODE) return ParentModeManager.unlock(context, code)
    val outcome = TotpVerificationService.verifyWithPinOrTotp(
        context, AppDatabase.getInstance(context).lockDao(), code, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
    )
    if (!outcome.authorized) return outcome
    val problem = applyGrant(context, ruleId, packageName, grant, source, session) ?: return outcome
    return TotpChallengeOutcome(false, message = problem)
}

/** The name of a rule for people. The main one is never called a "pool" on screen. */
internal val LockRuleEntity.displayName: String
    get() = if (ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID) "Games and limited apps" else name
