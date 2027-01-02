package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context

/**
 * The pages that are in front now, by name, from Android's own record. It needs Usage Access, but no accessibility
 * service, and it also knows pages whose content Android hides from that service. In split screen there are two.
 */
internal class PagesInFront {
    class Page(val page: SystemPage, val resumedAtUtc: Long) {
        val key: String get() = "${page.packageName}/${page.activityClass}"
    }

    private var lastLookUtc = 0L
    private val open = LinkedHashMap<String, Page>()

    /** The page that was opened last comes last. */
    @Synchronized
    fun look(context: Context): List<Page> {
        val now = System.currentTimeMillis()
        // Events can be written a moment late, so the last second is read again.
        val from = if (lastLookUtc in 1..now) lastLookUtc - 1_000L else now - FIRST_LOOK_MS
        runCatching {
            val events = context.getSystemService(UsageStatsManager::class.java).queryEvents(from, now) ?: return@runCatching
            lastLookUtc = now
            val event = UsageEvents.Event()
            while (events.getNextEvent(event)) onEvent(event.eventType, event.packageName, event.className.orEmpty(), event.timeStamp)
        }
        return open.values.toList()
    }

    private fun onEvent(type: Int, packageName: String, className: String, atUtc: Long) {
        val key = "$packageName/$className"
        when (type) {
            UsageEvents.Event.ACTIVITY_RESUMED -> {
                open.remove(key)
                open[key] = Page(SystemPage(packageName, "", "", className), atUtc)
            }
            UsageEvents.Event.ACTIVITY_PAUSED -> open.remove(key)
            // The end of an old copy can come after the start of a new one. A page whose app was ended sends nothing else.
            UsageEvents.Event.ACTIVITY_STOPPED -> open[key]?.let { if (atUtc - it.resumedAtUtc > LATE_STOP_MS) open.remove(key) }
            UsageEvents.Event.DEVICE_SHUTDOWN -> open.clear()
        }
    }

    @Synchronized
    fun forget() {
        lastLookUtc = 0L
        open.clear()
    }

    private companion object {
        const val FIRST_LOOK_MS = 10 * 60_000L
        const val LATE_STOP_MS = 5_000L
    }
}
