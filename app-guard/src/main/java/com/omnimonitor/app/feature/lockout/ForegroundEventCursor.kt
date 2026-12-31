package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.UsageTransition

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

internal data class VisibleAppsState(
    val latest: String? = null,
    private val latestMs: Long = 0L,
    private val openScreens: Map<String, Set<String>> = emptyMap()
) {
    val visible: Set<String> get() = openScreens.keys + setOfNotNull(latest)

    /** The same apps, but any event from [startMs] on counts as newer. */
    fun knownBefore(startMs: Long) = copy(latestMs = minOf(latestMs, startMs))

    fun after(event: UsageTransition): VisibleAppsState = when (event.eventType) {
        android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> {
            val isNewest = event.timestampMs >= latestMs
            VisibleAppsState(
                latest = if (isNewest) event.packageName else latest,
                latestMs = if (isNewest) event.timestampMs else latestMs,
                openScreens = openScreens + (event.packageName to openScreens[event.packageName].orEmpty() + event.className)
            )
        }
        android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED,
        android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED -> {
            val left = openScreens[event.packageName].orEmpty() - event.className
            copy(openScreens = if (left.isEmpty()) openScreens - event.packageName else openScreens + (event.packageName to left))
        }
        android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE,
        android.app.usage.UsageEvents.Event.KEYGUARD_SHOWN,
        android.app.usage.UsageEvents.Event.DEVICE_SHUTDOWN -> VisibleAppsState(latestMs = latestMs)
        else -> this
    }
}
