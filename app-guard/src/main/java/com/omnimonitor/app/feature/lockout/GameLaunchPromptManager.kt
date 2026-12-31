package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock

/**
 * Tracks one-time-per-launch "time remaining" prompts for non-shared games,
 * with a ~30s brief-switch grace so IME/volume/notification popups never re-trigger the dialog.
 */
object GameLaunchPromptManager {
    private const val PREFS = "omni_launch_prompt"
    private const val KEY_ENABLED = "launch_time_prompt_enabled"
    const val BRIEF_SWITCH_GRACE_MS = 30_000L

    private val acknowledgedPackages = mutableSetOf<String>()
    private val leftSinceElapsedMs = mutableMapOf<String, Long>()

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    @Synchronized
    fun shouldShowLaunchPrompt(
        context: Context?,
        packageName: String,
        remainingBudgetMs: Long,
        isScheduledLock: Boolean,
        nowElapsedMs: Long = safeElapsedRealtime()
    ): Boolean {
        if (context != null && !isEnabled(context)) return false
        if (isScheduledLock || remainingBudgetMs <= 0L) return false
        if (SharedAppSessionManager.isSharedTarget(packageName)) return false
        if (packageName in acknowledgedPackages) return false
        return true
    }

    @Synchronized
    fun markAcknowledged(packageName: String, nowElapsedMs: Long = safeElapsedRealtime()) {
        acknowledgedPackages.add(packageName)
        leftSinceElapsedMs.remove(packageName)
    }

    @Synchronized
    fun onForegroundChanged(
        visiblePackages: Set<String>,
        selfPackage: String = "com.omniguard.shared",
        nowElapsedMs: Long = safeElapsedRealtime()
    ) {
        if (visiblePackages.isEmpty()) return
        val nonTransient = visiblePackages.filterNot { isTransient(it, selfPackage) }
        if (nonTransient.isEmpty()) return

        val it = acknowledgedPackages.iterator()
        while (it.hasNext()) {
            val pkg = it.next()
            if (pkg in visiblePackages) {
                leftSinceElapsedMs.remove(pkg)
            } else {
                val leftAt = leftSinceElapsedMs.getOrPut(pkg) { nowElapsedMs }
                if (nowElapsedMs - leftAt >= BRIEF_SWITCH_GRACE_MS) {
                    it.remove()
                    leftSinceElapsedMs.remove(pkg)
                }
            }
        }
    }

    @Synchronized
    fun onScreenOff() {
        acknowledgedPackages.clear()
        leftSinceElapsedMs.clear()
    }

    private fun isTransient(pkg: String, selfPackage: String): Boolean =
        pkg == selfPackage ||
            pkg == "com.omniguard.shared" ||
            pkg == "com.omniguard.app" ||
            pkg == "com.android.systemui" ||
            pkg == "com.google.android.inputmethod.latin" ||
            pkg == "com.samsung.android.honeyboard" ||
            pkg.contains("inputmethod", ignoreCase = true)

    private fun safeElapsedRealtime(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
}
