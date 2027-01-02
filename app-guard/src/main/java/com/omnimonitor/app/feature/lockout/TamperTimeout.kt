package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock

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
 * Keeps Settings closed while the accessibility service is gone. It only learns about once a second which page is open,
 * so it is slower than the service, but it does not depend on it.
 */
object LockdownWatch {
    private const val FIRST_LOOK_MS = 10 * 60_000L

    private var lastLookUtc = 0L
    private var inFront: SystemPage? = null

    fun check(context: Context) {
        if (UrlBarGamingWatcherService.instance != null || !SelfProtection.mustBlock(context) || !SelfProtection.isLockedDown(context)) {
            lastLookUtc = 0L
            inFront = null
            return
        }
        val page = pageInFront(context) ?: return
        if (SelfProtectionPolicy.isClosedByName(page) && page.packageName !in SelfProtectionPolicy.INSTALLERS) {
            BlockerLauncher.launch(context, LockedAppActivity.ownerPageIntent(context, GuardSurface.LOCKDOWN, page.packageName))
        }
    }

    private fun pageInFront(context: Context): SystemPage? {
        val now = System.currentTimeMillis()
        val from = if (lastLookUtc in 1..now) lastLookUtc - 1_000L else now - FIRST_LOOK_MS
        lastLookUtc = now
        runCatching {
            val events = context.getSystemService(UsageStatsManager::class.java).queryEvents(from, now) ?: return@runCatching
            val event = UsageEvents.Event()
            while (events.getNextEvent(event)) {
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    inFront = SystemPage(event.packageName, "", "", event.className.orEmpty())
                }
            }
        }
        return inFront
    }

    internal fun resetForTest() {
        lastLookUtc = 0L
        inFront = null
    }
}
