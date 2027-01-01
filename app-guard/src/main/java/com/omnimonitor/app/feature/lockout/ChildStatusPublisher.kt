package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase

/** The short name of a [GuardStatus] in a report to the parent's phone. Never rename one: older apps read them. */
object GuardStatusCode {
    private const val OPEN = "OPEN"
    private const val NONE_PLANNED = "NONE"

    fun of(status: GuardStatus): String = when (status) {
        GuardStatus.Paused -> "PAUSED"
        is GuardStatus.ParentMode -> "PARENT"
        is GuardStatus.LockedByParent -> "LOCKED"
        is GuardStatus.StudySprint -> "SPRINT"
        is GuardStatus.Pass -> "PASS"
        is GuardStatus.NightQuiet -> "NIGHT"
        is GuardStatus.Study -> "STUDY"
        is GuardStatus.Break -> "BREAK"
        is GuardStatus.SaveGrace -> "SAVING"
        is GuardStatus.Exhausted -> if (status.nonePlanned) NONE_PLANNED else "USED_UP"
        is GuardStatus.Available -> OPEN
    }

    /** Null for a code that only a newer app knows. */
    fun statusOf(code: String, untilUtc: Long, leftMs: Long): GuardStatus? = when (code) {
        "PAUSED" -> GuardStatus.Paused
        "PARENT" -> GuardStatus.ParentMode(untilUtc)
        "LOCKED" -> GuardStatus.LockedByParent(untilUtc)
        "SPRINT" -> GuardStatus.StudySprint(untilUtc)
        "PASS" -> GuardStatus.Pass(untilUtc)
        "NIGHT" -> GuardStatus.NightQuiet(untilUtc)
        "STUDY" -> GuardStatus.Study(untilUtc)
        "BREAK" -> GuardStatus.Break(untilUtc)
        "SAVING" -> GuardStatus.SaveGrace(SessionEnforcementEngine.SAVE_GRACE_MS)
        "USED_UP", NONE_PLANNED -> GuardStatus.Exhausted(untilUtc, nonePlanned = code == NONE_PLANNED)
        OPEN -> GuardStatus.Available(leftMs.coerceAtLeast(0L))
        else -> null
    }

    fun isLocked(code: String): Boolean = code in setOf("LOCKED", "SPRINT", "NIGHT", "STUDY", "BREAK", "USED_UP", NONE_PLANNED)
}

/**
 * Tells the parent's phone what this child's phone shows. It runs on each change and every few minutes of play, over
 * whichever connection the family uses. The outbox keeps only the newest report.
 */
object ChildStatusPublisher {
    private const val WHILE_PLAYING_MS = 5 * 60_000L

    @Volatile private var lastKey: String? = null
    @Volatile private var lastElapsedMs = 0L

    /** Called when something on the child's screen changed, which during play is at least once a minute. */
    suspend fun onChange(context: Context) = report(context, always = false)

    /** Before a sync, so that the newest state goes out with it. */
    suspend fun publishNow(context: Context) {
        report(context, always = true)
        if (ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED) publishApps(context)
    }

    private suspend fun report(context: Context, always: Boolean) {
        if (ParentCommandEngine.getRole(context) != DeviceRole.CHILD_MANAGED) return
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        val (status, rule, usedMs) = GuardStatusResolver.load(context, now)
        val allowedMs = GrantsLedger.allowance(context, rule, now).effectiveBudgetMs
        val key = "${GuardStatusCode.of(status)}|${status.untilUtc?.div(60_000L)}|$allowedMs"
        val isDue = SystemClock.elapsedRealtime() - lastElapsedMs >= WHILE_PLAYING_MS
        if (always || isDue || key != lastKey) publish(context, status, usedMs, allowedMs, key)
    }

    private suspend fun publish(context: Context, status: GuardStatus, usedMs: Long, allowedMs: Long, key: String) {
        val secret = ParentCommandEngine.getPairedSecretBase32(context)?.let(TotpEngine::decodeBase32)?.takeIf { it.isNotEmpty() } ?: return
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        val sender = ChildPhone.ownSenderId(context)
        val used = (usedMs / 60_000L).toInt()
        val allowed = (allowedMs / 60_000L).toInt()
        val code = GuardStatusCode.of(status)
        // A parent's app from before version 2 reads only the first form. It is dated a moment earlier, so that a
        // current one prefers the other.
        val old = ParentCommandEngine.signChildStatus(
            secret, sender, used, allowed.coerceAtMost(1440), GuardStatusCode.isLocked(code), now - 1L
        )
        val current = ParentCommandEngine.signChildStatus2(secret, sender, used, allowed, code, status.untilUtc ?: 0L, now)
        if (!ParentCommandEngine.isParentCurrent(context)) FamilyOutbox.enqueue(context, old.toTokenString(), now)
        FamilyOutbox.enqueue(context, current.toTokenString(), now)
        lastKey = key
        lastElapsedMs = SystemClock.elapsedRealtime()
    }

    private suspend fun publishApps(context: Context) {
        val secret = ParentCommandEngine.getPairedSecretBase32(context)?.let(TotpEngine::decodeBase32)?.takeIf { it.isNotEmpty() } ?: return
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        val pm = context.packageManager
        val labels = AppDatabase.getInstance(context).lockDao().getMembersForRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
            .filter { !it.excluded }
            .map { runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it.packageName, 0)).toString() }.getOrDefault(it.packageName) }
        FamilyOutbox.enqueue(
            context, ParentCommandEngine.signRestrictedApps(secret, ChildPhone.ownSenderId(context), labels, now).toTokenString(), now
        )
    }

    internal fun resetForTest() {
        lastKey = null
        lastElapsedMs = 0L
    }
}
