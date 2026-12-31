package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting

/**
 * Decides when the "time left today" dialog is shown: once per opening of a game. A switch away for less than
 * [BRIEF_SWITCH_GRACE_MS], the keyboard or the notification shade do not count as a new opening.
 */
object GameLaunchPromptManager {
    private const val PREFS = "omni_launch_prompt"
    private const val KEY_ENABLED = "launch_time_prompt_enabled"
    const val BRIEF_SWITCH_GRACE_MS = 30_000L

    /** After "Keep Focus" the game may still be on screen for a moment, which is not a new opening. */
    const val DECLINE_SETTLE_MS = 3_000L

    /** An open dialog stops the count for this long at most, so it cannot be used to watch a game for free. */
    const val MAX_UNCOUNTED_MS = 60_000L

    private val acknowledgedPackages = mutableSetOf<String>()
    private val leftSinceElapsedMs = mutableMapOf<String, Long>()
    private val declinedAtElapsedMs = mutableMapOf<String, Long>()

    private var openPrompt: String? = null
    private var openSinceElapsedMs = 0L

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
        if (isScheduledLock || remainingBudgetMs <= 0L) return false
        if (SharedAppSessionManager.isSharedTarget(packageName)) return false
        if (packageName in acknowledgedPackages) return false
        if (declinedAtElapsedMs[packageName]?.let { nowElapsedMs - it < DECLINE_SETTLE_MS } == true) return false
        return context == null || isEnabled(context)
    }

    /** The game may run without another dialog until it has been away for [BRIEF_SWITCH_GRACE_MS]. */
    @Synchronized
    fun markAcknowledged(packageName: String, nowElapsedMs: Long = safeElapsedRealtime()) {
        acknowledgedPackages.add(packageName)
        leftSinceElapsedMs.remove(packageName)
        declinedAtElapsedMs.remove(packageName)
        declinedAtElapsedMs.values.removeAll { nowElapsedMs - it >= DECLINE_SETTLE_MS }
    }

    /** The user left the dialog without choosing to play, so the next opening asks again. */
    @Synchronized
    fun markDeclined(packageName: String, nowElapsedMs: Long = safeElapsedRealtime()) {
        acknowledgedPackages.remove(packageName)
        leftSinceElapsedMs.remove(packageName)
        declinedAtElapsedMs[packageName] = nowElapsedMs
    }

    @Synchronized
    fun onPromptVisible(packageName: String, nowElapsedMs: Long = safeElapsedRealtime()) {
        if (openPrompt == packageName) return
        openPrompt = packageName
        openSinceElapsedMs = nowElapsedMs
    }

    @Synchronized
    fun onPromptHidden() {
        openPrompt = null
    }

    /** The game that waits behind the open dialog. Its time is not counted. */
    @Synchronized
    fun packageBehindPrompt(nowElapsedMs: Long = safeElapsedRealtime()): String? =
        openPrompt?.takeIf { nowElapsedMs - openSinceElapsedMs < MAX_UNCOUNTED_MS }

    @Synchronized
    fun onForegroundChanged(
        visiblePackages: Set<String>,
        selfPackage: String = "com.omniguard.shared",
        nowElapsedMs: Long = safeElapsedRealtime()
    ) {
        if (visiblePackages.all { SharedAppSessionManager.isTransientSystemOrIme(it, selfPackage) }) return

        val it = acknowledgedPackages.iterator()
        while (it.hasNext()) {
            val pkg = it.next()
            val visible = pkg in visiblePackages
            val leftAt = leftSinceElapsedMs[pkg] ?: nowElapsedMs
            // Also checked on the return: between two slow ticks nobody noticed that the time was up.
            if (nowElapsedMs - leftAt >= BRIEF_SWITCH_GRACE_MS) {
                it.remove()
                leftSinceElapsedMs.remove(pkg)
            } else if (visible) {
                leftSinceElapsedMs.remove(pkg)
            } else {
                leftSinceElapsedMs[pkg] = leftAt
            }
        }
    }

    @Synchronized
    fun onScreenOff() {
        acknowledgedPackages.clear()
        leftSinceElapsedMs.clear()
        declinedAtElapsedMs.clear()
    }

    @VisibleForTesting
    @Synchronized
    internal fun resetForTest() {
        onScreenOff()
        openPrompt = null
    }

    private fun safeElapsedRealtime(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
}
