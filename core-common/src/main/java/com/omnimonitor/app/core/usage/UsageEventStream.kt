package com.omnimonitor.app.core.usage

import android.app.usage.UsageEvents
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Context

data class UsageTransition(val packageName: String, val className: String, val eventType: Int, val timestampMs: Long)

/** One app on the screen without a break. */
data class ForegroundSession(val packageName: String, val startMs: Long, val endMs: Long) {
    val durationMs get() = endMs - startMs
}

/**
 * Which apps are on the screen, step by step. OmniGuard's limits and OmniMonitor's screen time both use this, so they
 * count the same minutes. The last opened app counts until another one opens or the screen goes off, because Android
 * also reports it as paused under a dialog.
 */
data class VisibleAppsState(
    val latest: String? = null,
    private val latestMs: Long = 0L,
    private val openScreens: Map<String, Set<String>> = emptyMap()
) {
    val visible: Set<String> get() = openScreens.keys + setOfNotNull(latest)

    /** The same apps, but any event from [startMs] on counts as newer. */
    fun knownBefore(startMs: Long) = copy(latestMs = minOf(latestMs, startMs))

    fun after(event: UsageTransition): VisibleAppsState = when (event.eventType) {
        Event.ACTIVITY_RESUMED -> {
            val isNewest = event.timestampMs >= latestMs
            VisibleAppsState(
                latest = if (isNewest) event.packageName else latest,
                latestMs = if (isNewest) event.timestampMs else latestMs,
                openScreens = openScreens + (event.packageName to openScreens[event.packageName].orEmpty() + event.className)
            )
        }
        Event.ACTIVITY_PAUSED,
        Event.ACTIVITY_STOPPED -> {
            val left = openScreens[event.packageName].orEmpty() - event.className
            copy(openScreens = if (left.isEmpty()) openScreens - event.packageName else openScreens + (event.packageName to left))
        }
        Event.SCREEN_NON_INTERACTIVE,
        Event.KEYGUARD_SHOWN,
        Event.DEVICE_SHUTDOWN -> VisibleAppsState(latestMs = latestMs)
        else -> this
    }
}

/** The one reader of Android's usage events. */
object UsageEventStream {
    /** An app that was already open at the start of a period is found this far back. */
    const val LOOK_BACK_MS = 4 * 60 * 60_000L

    private val VISIBILITY = setOf(
        Event.ACTIVITY_RESUMED, Event.ACTIVITY_PAUSED, Event.ACTIVITY_STOPPED,
        Event.SCREEN_NON_INTERACTIVE, Event.KEYGUARD_SHOWN, Event.DEVICE_SHUTDOWN, Event.DEVICE_STARTUP
    )

    /** In the order of time and without repeats. Null when Android does not answer, which is not the same as "nothing". */
    fun read(context: Context, fromMs: Long, toMs: Long, types: Set<Int> = VISIBILITY): List<UsageTransition>? = runCatching {
        val events: UsageEvents = context.getSystemService(UsageStatsManager::class.java)?.queryEvents(fromMs, toMs) ?: return null
        val event = Event()
        buildList {
            while (events.getNextEvent(event)) {
                if (event.eventType in types) {
                    add(UsageTransition(event.packageName.orEmpty(), event.className.orEmpty(), event.eventType, event.timeStamp))
                }
            }
        }.distinct().sortedBy { it.timestampMs }
    }.getOrNull()

    /** Reads what was on the screen between [fromMs] and [toMs]. Empty without Usage Access. */
    fun sessions(context: Context, fromMs: Long, toMs: Long): Sequence<ForegroundSession> =
        sessions(read(context, fromMs - LOOK_BACK_MS, toMs).orEmpty(), fromMs, toMs)

    /** [events] may begin before [fromMs]. Every session is cut to the period, so a day ends at midnight. */
    fun sessions(events: List<UsageTransition>, fromMs: Long, toMs: Long): Sequence<ForegroundSession> = sequence {
        var state = VisibleAppsState()
        val since = mutableMapOf<String, Long>()
        val seen = mutableSetOf<String>()
        var firstAllClosedMs: Long? = null
        var previousMs = fromMs

        suspend fun SequenceScope<ForegroundSession>.emit(pkg: String, startMs: Long, endMs: Long) {
            val session = ForegroundSession(pkg, maxOf(startMs, fromMs), minOf(endMs, toMs))
            if (session.durationMs > 0L) yield(session)
        }

        for (event in events) {
            val pkg = event.packageName
            val left = event.eventType == Event.ACTIVITY_PAUSED || event.eventType == Event.ACTIVITY_STOPPED
            // Left without having been opened: it was open since before the first event.
            if (left && pkg !in seen) emit(pkg, fromMs, minOf(event.timestampMs, firstAllClosedMs ?: Long.MAX_VALUE))
            seen += pkg

            // The phone went off without saying so. The time in between was not use.
            val restarted = event.eventType == Event.DEVICE_STARTUP
            val next = if (restarted) VisibleAppsState() else state.after(event)
            val at = if (restarted) previousMs else event.timestampMs
            for (gone in state.visible - next.visible) emit(gone, since.remove(gone) ?: fromMs, at)
            for (new in next.visible - state.visible) since[new] = event.timestampMs
            if (firstAllClosedMs == null && !left && event.eventType != Event.ACTIVITY_RESUMED) firstAllClosedMs = at
            state = next
            previousMs = event.timestampMs
        }
        for (pkg in state.visible) emit(pkg, since[pkg] ?: fromMs, toMs)
    }

    /** The app in front at [atMs], or null when the screen was off or nothing is known. */
    fun foregroundAt(context: Context, atMs: Long): String? =
        read(context, atMs - LOOK_BACK_MS, atMs).orEmpty().fold(VisibleAppsState(), VisibleAppsState::after).latest
}
