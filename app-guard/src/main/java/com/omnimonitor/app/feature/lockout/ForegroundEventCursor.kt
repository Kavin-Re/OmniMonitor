package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.usage.UsageTransition
import com.omnimonitor.app.core.usage.VisibleAppsState

/**
 * Knows which apps are open without reading hours of usage events on every tick.
 * Events up to [settledUntil] are folded into a state. Only newer ones are read again, with an overlap because
 * Android may deliver an event a little late.
 */
internal class ForegroundEventCursor {
    private var state = VisibleAppsState()
    private var settledUntil = 0L
    private var rebuiltAtElapsed = 0L
    private var clockOffset = 0L

    fun update(
        wallNowMs: Long,
        trustedNowMs: Long,
        elapsedMs: Long,
        load: (startMs: Long, endMs: Long) -> List<UsageTransition>
    ): VisibleAppsState {
        val offset = wallNowMs - elapsedMs
        val clockChanged = kotlin.math.abs(offset - clockOffset) > CLOCK_TOLERANCE_MS
        val earliestNow = minOf(wallNowMs, trustedNowMs)
        if (settledUntil == 0L || clockChanged || elapsedMs - rebuiltAtElapsed > REBUILD_EVERY_MS) {
            // An app that has been open for longer than the look-back has no event in it. What was known stays, and the
            // events read again correct it.
            val lookBack = if (settledUntil == 0L) FIRST_LOOK_BACK_MS else LOOK_BACK_MS
            settledUntil = earliestNow - lookBack
            state = state.knownBefore(settledUntil)
            rebuiltAtElapsed = elapsedMs
            clockOffset = offset
        }
        val events = load(settledUntil, maxOf(wallNowMs, trustedNowMs)).sortedBy { it.timestampMs }
        val newSettled = maxOf(settledUntil, earliestNow - OVERLAP_MS)
        val (old, recent) = events.partition { it.timestampMs < newSettled }
        state = old.fold(state, VisibleAppsState::after)
        settledUntil = newSettled
        return recent.fold(state, VisibleAppsState::after)
    }

    companion object {
        const val LOOK_BACK_MS = 4 * 60 * 60_000L

        /** After a start of the process nothing is known yet, so a whole day is read once. */
        const val FIRST_LOOK_BACK_MS = 24 * 60 * 60_000L
        const val OVERLAP_MS = 2_000L
        const val REBUILD_EVERY_MS = 10 * 60_000L
        private const val CLOCK_TOLERANCE_MS = 1_000L
    }
}

/**
 * A web app only starts in its own package. The page then runs in an activity of the browser, in the same task and
 * without an address bar. This gives that time to the web app that was opened last before it.
 */
internal class WebAppHosts {
    private val openedAt = java.util.TreeMap<Long, String>()

    fun attribute(events: List<UsageTransition>): List<UsageTransition> = events.map { event ->
        if (GameClassifier.isWebApp(event.packageName)) {
            if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) remember(event)
            event
        } else if (HOST in event.className) {
            // The same events are read more than once, so the answer depends on their time and not on their order.
            openedAt.floorEntry(event.timestampMs)?.let { event.copy(packageName = it.value) } ?: event
        } else event
    }

    private fun remember(event: UsageTransition) {
        openedAt[event.timestampMs] = event.packageName
        while (openedAt.size > KEEP) openedAt.pollFirstEntry()
    }

    private companion object {
        /** org.chromium.chrome.browser.webapps.SameTaskWebApkActivity, also in browsers built from Chromium. */
        const val HOST = "WebApkActivity"
        const val KEEP = 50
    }
}
