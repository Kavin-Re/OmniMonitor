package com.omnimonitor.app.feature.lockout

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * A short break from Android's settings after somebody opened a page that protects OmniGuard. Without it every return
 * from the recent apps is a new chance to tap faster than the cover. Any right PIN or code ends it.
 */
object TamperTimeout {
    internal val STEPS_MS = listOf(60_000L, 5 * 60_000L, 15 * 60_000L)

    private var attempts = 0

    @Volatile
    private var untilElapsedMs = 0L

    fun isActive(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean = nowElapsedMs < untilElapsedMs

    /** Returns true when the phone should be locked: this was not the first attempt in a row. */
    @Synchronized
    fun onAttempt(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!isActive(nowElapsedMs)) attempts = 0
        untilElapsedMs = maxOf(untilElapsedMs, nowElapsedMs + STEPS_MS[attempts.coerceAtMost(STEPS_MS.lastIndex)])
        attempts++
        return attempts > 1
    }

    @Synchronized
    fun clear() {
        attempts = 0
        untilElapsedMs = 0L
    }
}

/** Somebody who opens Shorts again and again gets a break from all of YouTube, so that tapping on does not pay off. */
object ShortsBreak {
    internal const val WINDOW_MS = 60_000L
    internal const val BREAK_MS = 2 * 60_000L
    internal const val OPENINGS = 3

    private val openings = ArrayDeque<Long>()

    @Volatile
    private var untilElapsedMs = 0L

    fun isActive(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean = nowElapsedMs < untilElapsedMs

    @Synchronized
    fun onOpened(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        openings += nowElapsedMs
        while (nowElapsedMs - openings.first() > WINDOW_MS) openings.removeFirst()
        if (openings.size < OPENINGS) return
        openings.clear()
        untilElapsedMs = nowElapsedMs + BREAK_MS
    }

    @Synchronized
    fun clear() {
        openings.clear()
        untilElapsedMs = 0L
    }
}

/**
 * Keeps Settings closed while the accessibility service is gone. It looks ten times a second which pages are in front,
 * but only during a lockdown with the screen on. It is slower than the service, but it does not depend on it.
 */
object LockdownWatch {
    internal const val STEP_MS = 100L

    /** A page that stays although the PIN page was opened, for example in split screen, is asked for again after this. */
    private const val ASK_AGAIN_MS = 1_000L
    private const val MAX_ASKS = 3

    /** Right after unlocking the page from before may come back. That is no new attempt and must not lock for ever. */
    private const val UNLOCK_SETTLE_MS = 3_000L
    private const val LOCK_GAP_MS = 3_000L

    private val front = PagesInFront()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private class Ask(val resumedAtUtc: Long) {
        var count = 0
        var lastAtMs = 0L
    }

    private val asks = mutableMapOf<String, Ask>()
    private var lockedFor: String? = null
    private var lastLockAtMs: Long? = null
    private var unlockedAtMs = 0L
    private var wasLocked = false

    fun isNeeded(context: Context): Boolean = UrlBarGamingWatcherService.instance == null &&
        SelfProtection.mustBlock(context) && SelfProtection.isLockedDown(context)

    /** Something was turned off, so the watch may be needed from now on. */
    fun wake() {
        wakeSignal.trySend(Unit)
    }

    suspend fun run(context: Context, screenOn: StateFlow<Boolean>) {
        while (true) {
            if (!runCatching { isNeeded(context) }.getOrDefault(false)) {
                forget()
                wakeSignal.receive()
                continue
            }
            screenOn.first { it }
            runCatching { check(context) }
            delay(STEP_MS)
        }
    }

    @Synchronized
    fun check(context: Context) {
        if (!isNeeded(context)) return forget()
        val nowMs = SystemClock.elapsedRealtime()
        val pages = front.look(context)
        if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            wasLocked = true
            return
        }
        if (wasLocked) {
            wasLocked = false
            unlockedAtMs = nowMs
        }
        if (nowMs - unlockedAtMs >= UNLOCK_SETTLE_MS && pages.none { it.key == lockedFor }) lockedFor = null
        asks.entries.removeAll { (key, ask) -> pages.none { it.key == key && it.resumedAtUtc == ask.resumedAtUtc } }

        val closed = pages.filter { SelfProtectionPolicy.isClosedByName(it.page) }
        val serious = closed.lastOrNull { SelfProtectionPolicy.canRemoveGuard(it.page) && it.key != lockedFor }
        // The owner's two minutes ran out on the page. The PIN page is enough then.
        if (serious != null && !OwnerWindow.ranOut() && lastLockAtMs.let { it == null || nowMs - it >= LOCK_GAP_MS } && SelfProtection.isAdminActive(context)) {
            lockedFor = serious.key
            lastLockAtMs = nowMs
            SettingsTask.clear(context)
            SelfProtection.lockThroughAdmin(context)
            return
        }
        closed.lastOrNull()?.let { askOn(context, it, nowMs) }
    }

    private fun askOn(context: Context, page: PagesInFront.Page, nowMs: Long) {
        val ask = asks.getOrPut(page.key) { Ask(page.resumedAtUtc) }
        if (ask.count >= MAX_ASKS || ask.count > 0 && nowMs - ask.lastAtMs < ASK_AGAIN_MS) return
        // Home ends a split screen. The PIN page alone would only take the other half.
        if (ask.count > 0) SettingsTask.goHome(context)
        ask.count++
        ask.lastAtMs = nowMs
        openPinPage(context, page.page.packageName)
    }

    /** During a lockdown the first thing after unlocking is the PIN page. Going Home from there stays possible. */
    fun onUnlocked(context: Context) {
        if (!SelfProtection.mustBlock(context) || !SelfProtection.isLockedDown(context)) return
        SettingsTask.clear(context)
        openPinPage(context, SelfProtectionPolicy.SETTINGS)
    }

    private fun openPinPage(context: Context, packageName: String) {
        BlockerLauncher.launch(context, LockedAppActivity.ownerPageIntent(context, GuardSurface.LOCKDOWN, packageName))
    }

    @Synchronized
    private fun forget() {
        front.forget()
        asks.clear()
        lockedFor = null
        wasLocked = false
    }

    internal fun resetForTest() {
        forget()
        lastLockAtMs = null
        unlockedAtMs = 0L
    }
}

/** What can be done to Android's settings without the accessibility service. Android may ignore each of these. */
internal object SettingsTask {
    /**
     * Ends the open pages of Settings, so that the recent apps cannot bring the device admin page back. Android's own
     * page ends itself at once when it is started as a new task, and the flags end the old task before that.
     */
    fun clear(context: Context) {
        runCatching {
            context.startActivity(
                Intent().setClassName(SelfProtectionPolicy.SETTINGS, SelfProtectionPolicy.DEVICE_ADMIN_PAGE).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            )
        }
    }

    fun goHome(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
