package com.omnimonitor.app.core.usage

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserManager

data class UsageTransition(val packageName: String, val className: String, val eventType: Int, val timestampMs: Long)

/** One app on the screen without a break. */
data class ForegroundSession(val packageName: String, val startMs: Long, val endMs: Long) {
    val durationMs get() = endMs - startMs
}

/** One page (activity) of an app. Several copies of it share its name, which is all that Android tells. */
data class ScreenPage(
    val resumed: Boolean,
    val pausedAtMs: Long = 0L,
    /** It was paused and opened again. If that was a second copy, the end of the first one is still to come. */
    val oldCopyMayStop: Boolean = false
)

/**
 * Which apps are on the screen, step by step. OmniGuard's limits and OmniMonitor's screen time both use this, so they
 * count the same minutes. The last opened app counts until another one opens or the screen goes off, because Android
 * also reports it as paused under a dialog.
 */
data class VisibleAppsState(
    val latest: String? = null,
    private val latestMs: Long = 0L,
    private val pages: Map<String, Map<String, ScreenPage>> = emptyMap()
) {
    /** The app in front, and every app that Android calls active. */
    val visible: Set<String> get() = pages.filterValues { it.values.any(ScreenPage::resumed) }.keys + setOfNotNull(latest)

    /**
     * Since when an app counts as shown although it is only paused: a floating video, or an app behind a dialog. A page
     * that was really left is stopped within ten seconds.
     */
    fun shownWhilePausedSince(): Map<String, Long> = buildMap {
        for ((pkg, open) in pages) {
            val paused = open.values.filter { !it.resumed }.minOfOrNull { it.pausedAtMs } ?: continue
            put(pkg, paused + STOPPED_WITHIN_MS)
        }
    }

    /** [visible] and the apps of [shownWhilePausedSince]. */
    fun visibleAt(atMs: Long): Set<String> = visible + shownWhilePausedSince().filterValues { it <= atMs }.keys

    /** The same apps, but any event from [startMs] on counts as newer. */
    fun knownBefore(startMs: Long) = copy(latestMs = minOf(latestMs, startMs))

    fun after(event: UsageTransition): VisibleAppsState {
        val page = pages[event.packageName]?.get(event.className)
        return when (event.eventType) {
            Event.ACTIVITY_RESUMED -> {
                val isNewest = event.timestampMs >= latestMs
                VisibleAppsState(
                    latest = if (isNewest) event.packageName else latest,
                    latestMs = if (isNewest) event.timestampMs else latestMs,
                    pages = with(event, ScreenPage(resumed = true, oldCopyMayStop = page != null && (!page.resumed || page.oldCopyMayStop)))
                )
            }
            // A page that was not known to be open is going away with the screen, so it is not a floating one.
            Event.ACTIVITY_PAUSED ->
                if (page?.resumed == true) copy(pages = with(event, ScreenPage(resumed = false, pausedAtMs = event.timestampMs))) else this
            Event.ACTIVITY_STOPPED -> when {
                page == null -> this
                page.resumed && page.oldCopyMayStop -> copy(pages = with(event, page.copy(oldCopyMayStop = false)))
                else -> copy(pages = with(event, null))
            }
            Event.SCREEN_NON_INTERACTIVE,
            Event.KEYGUARD_SHOWN,
            Event.DEVICE_SHUTDOWN -> VisibleAppsState(latestMs = latestMs)
            else -> this
        }
    }

    private fun with(event: UsageTransition, page: ScreenPage?): Map<String, Map<String, ScreenPage>> {
        val rest = pages[event.packageName].orEmpty() - event.className
        val open = if (page == null) rest else rest + (event.className to page)
        return if (open.isEmpty()) pages - event.packageName else pages + (event.packageName to open)
    }

    companion object {
        const val STOPPED_WITHIN_MS = 10_000L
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

    /**
     * In the order of time and without repeats. Null when Android does not answer, which is not the same as "nothing".
     * Android itself returns an empty list in both cases.
     */
    fun read(context: Context, fromMs: Long, toMs: Long, types: Set<Int> = VISIBILITY): List<UsageTransition>? = runCatching {
        val events: UsageEvents = context.getSystemService(UsageStatsManager::class.java)?.queryEvents(fromMs, toMs) ?: return null
        val event = Event()
        buildList {
            while (events.getNextEvent(event)) {
                if (event.eventType in types) {
                    add(UsageTransition(event.packageName.orEmpty(), event.className.orEmpty(), event.eventType, event.timeStamp))
                }
            }
        }.distinct().sortedBy { it.timestampMs }.ifEmpty { if (mayRead(context)) emptyList() else null }
    }.getOrNull()

    private fun mayRead(context: Context): Boolean {
        val mode = context.getSystemService(AppOpsManager::class.java)
            .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        val granted = mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT &&
            context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        // Before the first unlock after a restart Android has no events for anybody.
        return granted && context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    }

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
            val at = if (restarted) previousMs else event.timestampMs
            for ((app, fromPauseMs) in state.shownWhilePausedSince()) if (fromPauseMs <= at) since.putIfAbsent(app, fromPauseMs)
            val next = if (restarted) VisibleAppsState() else state.after(event)
            val shown = next.visibleAt(at)
            for (gone in since.keys - shown) emit(gone, since.remove(gone) ?: fromMs, at)
            for (new in shown - since.keys) since[new] = event.timestampMs
            if (firstAllClosedMs == null && !left && event.eventType != Event.ACTIVITY_RESUMED) firstAllClosedMs = at
            state = next
            previousMs = event.timestampMs
        }
        for ((app, fromPauseMs) in state.shownWhilePausedSince()) since.putIfAbsent(app, fromPauseMs)
        for ((pkg, startMs) in since) emit(pkg, startMs, toMs)
    }

    /** The app in front at [atMs], or null when the screen was off or nothing is known. */
    fun foregroundAt(context: Context, atMs: Long): String? =
        read(context, atMs - LOOK_BACK_MS, atMs).orEmpty().fold(VisibleAppsState(), VisibleAppsState::after).latest
}
