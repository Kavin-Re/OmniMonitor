package com.omnimonitor.app.feature.lockout

import com.omniguard.app.R
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import com.omniguard.app.BuildConfig
import com.omniguard.app.GuardMonitorService
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.usage.UsageEventStream
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniAlerts

/**
 * Zero-ritual Parent Mode for shared phones.
 *
 * One accepted PIN, code or recovery code pauses all limits until:
 * - the phone locks: ends at once, also within the grace below;
 * - the screen stays off, or a screensaver runs, for [SCREEN_OFF_GRACE_MS];
 * - the home screen is all that is open for [HOME_IDLE_TIMEOUT_MS];
 * - [MAX_DURATION_MS] have passed;
 * - the parent taps "End Now".
 *
 * The phone can sleep through a lock, so a missed tick must never keep the mode alive. The screen-off time is saved,
 * and it is checked when the screen comes back and again after a restart of the app.
 *
 * Also stores [isChildSharesFingerprint], which removes the fingerprint button from the lock screen.
 */
object ParentModeManager {
    private const val PREFS = "omniguard_parent_mode"
    private const val KEY_STARTED_ELAPSED = "started_elapsed_ms"
    private const val KEY_SCREEN_OFF_ELAPSED = "screen_off_elapsed_ms"
    private const val KEY_BOOT_COUNT = "boot_count"
    private const val KEY_CHILD_SHARES_FINGERPRINT = "child_shares_fingerprint"

    const val MAX_DURATION_MS = 60L * 60_000L
    const val SCREEN_OFF_GRACE_MS = 20_000L
    const val HOME_IDLE_TIMEOUT_MS = 2L * 60_000L
    const val PARENT_MODE_NOTIF_ID = 9415
    private const val PARENT_MODE_ACTION = "Parent Mode started"
    const val HOW_IT_ENDS = "Ends when the phone locks, after 2 minutes on the home screen, or after 1 hour."

    @Volatile
    private var startedAtElapsedMs: Long? = null
    @Volatile
    private var screenOffSinceElapsedMs: Long? = null
    @Volatile
    private var idleOnHomeSinceElapsedMs: Long? = null
    /** Android calls the phone "interactive" while a screensaver runs. */
    @Volatile
    private var dreaming = false

    /** Without a choice, a phone that is used together counts as one where a child's finger may be enrolled. */
    fun isChildSharesFingerprint(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_CHILD_SHARES_FINGERPRINT)) return prefs.getBoolean(KEY_CHILD_SHARES_FINGERPRINT, true)
        return BuildConfig.SHARED_PHONE_ONLY || (
            ParentCommandEngine.getRole(context) == DeviceRole.STANDALONE &&
                SharedAppSessionManager.isSharedModeActive(context)
            )
    }

    fun setChildSharesFingerprint(context: Context, shares: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CHILD_SHARES_FINGERPRINT, shares)
            .apply()
    }

    /** A child's own phone has no Parent Mode: its limits are changed from the parent's phone. */
    fun isOffered(context: Context): Boolean =
        ParentCommandEngine.getRole(context) != DeviceRole.CHILD_MANAGED && !SelfProtection.isChildPhone(context)

    /** Checks the code, and when it is right starts Parent Mode and opens everything that was locked. */
    suspend fun unlock(context: Context, code: String): TotpChallengeOutcome {
        if (!isOffered(context)) return TotpChallengeOutcome(false, message = "Parent Mode is not available on a child's phone.")
        val dao = AppDatabase.getInstance(context).lockDao()
        val outcome = TotpVerificationService.verifyWithPinOrTotp(
            context, dao, code, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime(), action = PARENT_MODE_ACTION
        )
        if (outcome.authorized) startForOwner(context, outcome.unlock)
        return outcome
    }

    /** Call only after the code was right, or inside an owner session. */
    internal suspend fun startForOwner(context: Context, unlock: ParentUnlock?) {
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val nowElapsed = safeElapsedRealtime()
        // Ends and records a mode that is over, so that only one that is really still on is continued.
        val wasOn = isActive(context, nowElapsed)
        startParentMode(context, nowElapsed)
        ParentAuditTracker.onParentModeStarted(context, unlock, nowUtc, nowElapsed)
        val dao = AppDatabase.getInstance(context).lockDao()
        ParentAuditTracker.onGranted(
            context, dao, ParentAuditTracker.MODE_STARTED, if (wasOn) "Again, for another hour" else "", PARENT_MODE_ACTION, unlock, nowUtc
        )
        GameLockoutCoordinator.tickEnforcement(context)
    }

    /** The parent hands the phone back: everything a code opened ends, also a session from before Parent Mode. */
    suspend fun endNow(context: Context) {
        endParentMode(context)
        SharedAppSessionManager.endAdultSession(context)
        ParentAuditTracker.flush(context)
        GameLockoutCoordinator.tickEnforcement(context)
    }

    @Synchronized
    fun startParentMode(
        context: Context?,
        nowElapsedMs: Long = safeElapsedRealtime()
    ) {
        startedAtElapsedMs = nowElapsedMs
        screenOffSinceElapsedMs = null
        idleOnHomeSinceElapsedMs = null
        dreaming = false
        context?.let {
            prefs(it).edit()
                .putLong(KEY_STARTED_ELAPSED, nowElapsedMs)
                .remove(KEY_SCREEN_OFF_ELAPSED)
                .putInt(KEY_BOOT_COUNT, SharedAppSessionManager.safeBootCount(it))
                .apply()
            postOngoingNotification(it)
            com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.notifyPolicyChanged()
            com.omniguard.app.GuardWidgetProvider.requestUpdate(it)
        }
    }

    /** Until [MAX_DURATION_MS] are over, or null when the mode is off. */
    @Synchronized
    fun remainingMs(context: Context? = null, nowElapsedMs: Long = safeElapsedRealtime()): Long? {
        if (!isActive(context, nowElapsedMs)) return null
        val started = startedAtElapsedMs ?: return null
        return (MAX_DURATION_MS - (nowElapsedMs - started)).coerceAtLeast(0L)
    }

    fun expiresAtUtc(
        context: Context? = null,
        nowUtc: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = safeElapsedRealtime()
    ): Long? = remainingMs(context, nowElapsedMs)?.let { nowUtc + it }

    /** [endedAtElapsedMs]: when it is known better than "now at the latest". The phone may have slept since then. */
    @Synchronized
    fun endParentMode(
        context: Context? = null, nowElapsedMs: Long = safeElapsedRealtime(), endedAtElapsedMs: Long? = null
    ) {
        if (context != null) {
            val saved = prefs(context)
            val started = startedAtElapsedMs ?: saved.getLong(KEY_STARTED_ELAPSED, -1L).takeIf { it >= 0L }
            val screenOff = screenOffSinceElapsedMs ?: saved.getLong(KEY_SCREEN_OFF_ELAPSED, -1L).takeIf { it >= 0L }
            val ended = listOfNotNull(
                endedAtElapsedMs ?: nowElapsedMs, started?.plus(MAX_DURATION_MS), screenOff?.plus(SCREEN_OFF_GRACE_MS)
            ).min()
            if (started != null) ParentAuditTracker.onParentModeEnded(context, ended)
        }
        val wasOn = startedAtElapsedMs != null || (context != null && prefs(context).contains(KEY_STARTED_ELAPSED))
        startedAtElapsedMs = null
        screenOffSinceElapsedMs = null
        idleOnHomeSinceElapsedMs = null
        context?.let {
            if (prefs(it).contains(KEY_STARTED_ELAPSED)) {
                lastSavedTime = readSavedTime(it)?.endedNow(it, nowElapsedMs)
                // Written at once: a mode that was ended must not come back when the process dies now.
                prefs(it).edit()
                    .remove(KEY_STARTED_ELAPSED)
                    .remove(KEY_SCREEN_OFF_ELAPSED)
                    .remove(KEY_BOOT_COUNT)
                    .commit()
            }
            cancelOngoingNotification(it)
            if (!wasOn) return
            com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.notifyPolicyChanged()
            com.omniguard.app.GuardWidgetProvider.requestUpdate(it)
        }
    }

    /** The screen went off or a screensaver started. The CPU may sleep before the next tick, so the time is saved here. */
    @Synchronized
    fun onScreenOff(
        context: Context? = null,
        nowElapsedMs: Long = safeElapsedRealtime(),
        isKeyguardLocked: Boolean = false,
        isDream: Boolean = false
    ) {
        dreaming = isDream
        if (!isActive(context, nowElapsedMs)) return
        if (isKeyguardLocked) {
            endParentMode(context, nowElapsedMs)
        } else if (screenOffSinceElapsedMs == null) {
            screenOffSinceElapsedMs = nowElapsedMs
            context?.let { prefs(it).edit().putLong(KEY_SCREEN_OFF_ELAPSED, nowElapsedMs).apply() }
        }
    }

    /** [wasUnlocked]: somebody has just opened a secure lock screen, so the phone was locked, whoever that was. */
    @Synchronized
    fun onScreenBack(
        context: Context? = null,
        nowElapsedMs: Long = safeElapsedRealtime(),
        isKeyguardLocked: Boolean = false,
        wasUnlocked: Boolean = false
    ) {
        dreaming = false
        if (isActive(context, nowElapsedMs) && (isKeyguardLocked || wasUnlocked)) endParentMode(context, nowElapsedMs)
    }

    @Synchronized
    fun isActive(
        context: Context? = null,
        nowElapsedMs: Long = safeElapsedRealtime()
    ): Boolean {
        if (startedAtElapsedMs == null && context != null) {
            restoreFromPrefs(context, nowElapsedMs)
        }
        val started = startedAtElapsedMs ?: return false
        if (nowElapsedMs - started >= MAX_DURATION_MS || wasOffTooLong(nowElapsedMs)) {
            // Without a context the notification could not be removed, so the next call with one ends the mode.
            context?.let { endParentMode(it, nowElapsedMs) }
            return false
        }
        return true
    }

    private fun wasOffTooLong(nowElapsedMs: Long): Boolean =
        screenOffSinceElapsedMs?.let { nowElapsedMs - it >= SCREEN_OFF_GRACE_MS } == true

    /** [visiblePackages] is null when nobody looked, and then being on the home screen is not judged. */
    @Synchronized
    fun evaluateAndTick(
        context: Context?,
        nowElapsedMs: Long,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        visiblePackages: Set<String>?,
        launcherPackages: Set<String>? = null
    ): Boolean {
        if (!isActive(context, nowElapsedMs)) return false

        // A phone lock always ends Parent Mode immediately, even during the 20s screen-off grace.
        if (isKeyguardLocked) {
            endParentMode(context, nowElapsedMs)
            return false
        }

        if (!isInteractive || dreaming) {
            onScreenOff(context, nowElapsedMs, isDream = dreaming)
            return true
        }

        if (screenOffSinceElapsedMs != null) {
            screenOffSinceElapsedMs = null
            context?.let { prefs(it).edit().remove(KEY_SCREEN_OFF_ELAPSED).apply() }
        }

        // OmniGuard itself is not idle: a parent who changes settings here is using the phone.
        val launchers = launcherPackages ?: context?.let { resolveHomePackage(it) }.orEmpty()
        val onlyHome = visiblePackages != null &&
            visiblePackages.all { pkg -> pkg in launchers || pkg == "com.android.systemui" }
        if (onlyHome) {
            val idleAt = idleOnHomeSinceElapsedMs ?: nowElapsedMs.also { idleOnHomeSinceElapsedMs = it }
            if (nowElapsedMs - idleAt >= HOME_IDLE_TIMEOUT_MS) {
                endParentMode(context, nowElapsedMs, idleAt + HOME_IDLE_TIMEOUT_MS)
                return false
            }
        } else {
            idleOnHomeSinceElapsedMs = null
        }
        context?.let { ParentAuditTracker.onParentModeSeen(it, nowElapsedMs) }
        return true
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Only after a restart of the app. When it cannot be shown that the phone stayed on and unlocked, the mode is over. */
    private fun restoreFromPrefs(context: Context, nowElapsedMs: Long) {
        val prefs = prefs(context)
        val started = prefs.getLong(KEY_STARTED_ELAPSED, -1L)
        if (started < 0L) return
        if (prefs.getInt(KEY_BOOT_COUNT, -1) != SharedAppSessionManager.safeBootCount(context) ||
            started > nowElapsedMs ||
            nowElapsedMs - started >= MAX_DURATION_MS ||
            prefs.contains(KEY_SCREEN_OFF_ELAPSED) ||
            mayHaveBeenLocked(context, nowElapsedMs - started)
        ) {
            // Nobody watched while the app was stopped, and after a restart of the phone its clock began again.
            endParentMode(
                context, nowElapsedMs,
                if (prefs.contains(KEY_SCREEN_OFF_ELAPSED)) Long.MAX_VALUE else ParentAuditTracker.parentModeSeenElapsedMs(context) ?: started
            )
            return
        }
        startedAtElapsedMs = started
    }

    /** The last time of this process, also when it is over by now. */
    private var lastSavedTime: SavedParentTime? = null

    /** For [UsageCatchUp]: whose time the last minutes were, as it is saved. */
    @Synchronized
    internal fun savedParentTime(context: Context): SavedParentTime? = readSavedTime(context) ?: lastSavedTime

    private fun readSavedTime(context: Context): SavedParentTime? {
        val prefs = prefs(context)
        val started = prefs.getLong(KEY_STARTED_ELAPSED, -1L).takeIf { it >= 0L } ?: return null
        val screenOff = prefs.getLong(KEY_SCREEN_OFF_ELAPSED, -1L).takeIf { it >= 0L }
        return SavedParentTime(
            target = null, startElapsedMs = started,
            endElapsedMs = listOfNotNull(started + MAX_DURATION_MS, screenOff).min(), bootCount = prefs.getInt(KEY_BOOT_COUNT, -1)
        )
    }

    private fun mayHaveBeenLocked(context: Context, sinceMs: Long): Boolean = runCatching {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return true
        val now = System.currentTimeMillis()
        val locks = setOf(UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.KEYGUARD_SHOWN)
        UsageEventStream.read(context, now - sinceMs - 1_000L, now + 1_000L, locks)?.isNotEmpty() ?: true
    }.getOrDefault(true)

    /**
     * The home app in use. Not every app that could be one: Settings has a hidden home page for the time before the
     * first unlock, and a parent in Settings is not idle.
     */
    internal fun resolveHomePackage(context: Context): Set<String> = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        setOfNotNull(context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName)
    }.getOrDefault(emptySet())

    @VisibleForTesting
    @Synchronized
    internal fun forgetInMemoryForTest() {
        startedAtElapsedMs = null
        screenOffSinceElapsedMs = null
        idleOnHomeSinceElapsedMs = null
        dreaming = false
        lastSavedTime = null
    }

    private fun postOngoingNotification(context: Context) {
        runCatching {
            OmniAlerts.ensureChannels(context)
            val endIntent = Intent(context, GuardMonitorService::class.java).apply {
                action = GuardMonitorService.ACTION_END_PARENT_MODE
            }
            val endPending = PendingIntent.getService(
                context,
                PARENT_MODE_NOTIF_ID,
                endIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val notif = NotificationCompat.Builder(context, NotificationTier.P3_QUIET_DIGEST.channelId)
                .setSmallIcon(R.drawable.ic_stat_app)
                .setContentTitle("Parent Mode is on")
                .setContentText("Limits are paused. $HOW_IT_ENDS")
                .setStyle(NotificationCompat.BigTextStyle().bigText("Limits are paused. $HOW_IT_ENDS"))
                .setOngoing(true)
                .setSilent(true)
                .addAction(0, "End Now", endPending)
                .build()
            nm.notify(PARENT_MODE_NOTIF_ID, notif)
        }
    }

    private fun cancelOngoingNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(PARENT_MODE_NOTIF_ID)
        }
    }

    private fun safeElapsedRealtime(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
}
