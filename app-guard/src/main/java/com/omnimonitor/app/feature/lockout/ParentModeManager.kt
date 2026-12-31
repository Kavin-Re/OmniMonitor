package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.omniguard.app.BuildConfig
import com.omniguard.app.GuardMonitorService
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter

/**
 * Zero-ritual "Parent Mode Until Lock" for shared phones.
 *
 * Entering the Parent PIN/TOTP once pauses all budgets, choosers, and locks until:
 * - Phone locks (`isKeyguardLocked == true`) -> ends immediately, even during grace.
 * - Screen stays off (`!isInteractive`) for >= 20s -> ends.
 * - Phone sits idle on Home/Launcher for >= 2m -> ends.
 * - 60m hard cap is reached -> ends.
 * - Parent taps "Lock Parent Mode" in the ongoing notification -> ends immediately.
 *
 * Also stores [isChildSharesFingerprint] (defaults true on `sharedPhone`), which disables
 * `BiometricPrompt` unlock in `LockedAppActivity` when the child's finger is enrolled.
 */
object ParentModeManager {
    private const val PREFS = "omniguard_parent_mode"
    private const val KEY_STARTED_ELAPSED = "started_elapsed_ms"
    private const val KEY_BOOT_COUNT = "boot_count"
    private const val KEY_CHILD_SHARES_FINGERPRINT = "child_shares_fingerprint"

    const val MAX_DURATION_MS = 60L * 60_000L
    const val SCREEN_OFF_GRACE_MS = 20_000L
    const val HOME_IDLE_TIMEOUT_MS = 2L * 60_000L
    const val PARENT_MODE_NOTIF_ID = 9415

    @Volatile
    private var startedAtElapsedMs: Long? = null
    @Volatile
    private var screenOffSinceElapsedMs: Long? = null
    @Volatile
    private var idleOnHomeSinceElapsedMs: Long? = null
    @Volatile
    private var cachedLauncherPackages: Set<String>? = null

    fun isChildSharesFingerprint(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(KEY_CHILD_SHARES_FINGERPRINT)) {
            prefs.getBoolean(KEY_CHILD_SHARES_FINGERPRINT, BuildConfig.SHARED_PHONE_ONLY)
        } else {
            BuildConfig.SHARED_PHONE_ONLY
        }
    }

    fun setChildSharesFingerprint(context: Context, shares: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CHILD_SHARES_FINGERPRINT, shares)
            .apply()
    }

    @Synchronized
    fun startParentMode(
        context: Context?,
        nowElapsedMs: Long = safeElapsedRealtime()
    ) {
        startedAtElapsedMs = nowElapsedMs
        screenOffSinceElapsedMs = null
        idleOnHomeSinceElapsedMs = null
        context?.let {
            it.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_STARTED_ELAPSED, nowElapsedMs)
                .putInt(KEY_BOOT_COUNT, SharedAppSessionManager.safeBootCount(it))
                .apply()
            postOngoingNotification(it)
        }
    }

    @Synchronized
    fun endParentMode(context: Context? = null) {
        startedAtElapsedMs = null
        screenOffSinceElapsedMs = null
        idleOnHomeSinceElapsedMs = null
        context?.let {
            it.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_STARTED_ELAPSED)
                .remove(KEY_BOOT_COUNT)
                .apply()
            cancelOngoingNotification(it)
        }
    }

    @Synchronized
    fun onScreenOff(nowElapsedMs: Long = safeElapsedRealtime()) {
        if (startedAtElapsedMs != null && screenOffSinceElapsedMs == null) {
            screenOffSinceElapsedMs = nowElapsedMs
        }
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
        if (nowElapsedMs - started >= MAX_DURATION_MS) {
            endParentMode(context)
            return false
        }
        return true
    }

    @Synchronized
    fun evaluateAndTick(
        context: Context?,
        nowElapsedMs: Long,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        visiblePackages: Set<String>,
        launcherPackages: Set<String>? = null
    ): Boolean {
        if (!isActive(context, nowElapsedMs)) return false

        // A phone lock always ends Parent Mode immediately, even during the 20s screen-off grace.
        if (isKeyguardLocked) {
            endParentMode(context)
            return false
        }

        if (!isInteractive) {
            val offAt = screenOffSinceElapsedMs ?: nowElapsedMs.also { screenOffSinceElapsedMs = it }
            if (nowElapsedMs - offAt >= SCREEN_OFF_GRACE_MS) {
                endParentMode(context)
                return false
            }
            return true
        }

        screenOffSinceElapsedMs = null

        val launchers = launcherPackages ?: context?.let { resolveLauncherPackages(it) }.orEmpty()
        val onlyLauncherOrSystem = visiblePackages.isEmpty() || visiblePackages.all { pkg ->
            pkg in launchers ||
                pkg == "com.android.systemui" ||
                pkg == context?.packageName
        }
        if (onlyLauncherOrSystem) {
            val idleAt = idleOnHomeSinceElapsedMs ?: nowElapsedMs.also { idleOnHomeSinceElapsedMs = it }
            if (nowElapsedMs - idleAt >= HOME_IDLE_TIMEOUT_MS) {
                endParentMode(context)
                return false
            }
        } else {
            idleOnHomeSinceElapsedMs = null
        }
        return true
    }

    private fun restoreFromPrefs(context: Context, nowElapsedMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val started = prefs.getLong(KEY_STARTED_ELAPSED, -1L)
        if (started < 0L) return
        val boot = prefs.getInt(KEY_BOOT_COUNT, -1)
        if (boot != SharedAppSessionManager.safeBootCount(context) ||
            started > nowElapsedMs ||
            nowElapsedMs - started >= MAX_DURATION_MS
        ) {
            endParentMode(context)
            return
        }
        startedAtElapsedMs = started
    }

    private fun resolveLauncherPackages(context: Context): Set<String> {
        cachedLauncherPackages?.let { return it }
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            context.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .toSet()
        }.getOrDefault(emptySet())
        cachedLauncherPackages = resolved
        return resolved
    }

    private fun postOngoingNotification(context: Context) {
        runCatching {
            OmniNotificationRouter.ensureChannels(context)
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
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("Parent Mode active")
                .setContentText("All limits paused until screen lock or 2m idle.")
                .setOngoing(true)
                .setSilent(true)
                .addAction(0, "Lock Parent Mode", endPending)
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
