package com.omnimonitor.app.telemetry.notifications

import android.app.Notification
import android.os.SystemClock
import android.service.notification.StatusBarNotification

/** Apps post the same notification again for every progress step. Only the first one belongs in the history. */
class NotificationDuplicateFilter(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val ongoing = LruKeys<Unit>()
    private val recent = LruKeys<Long>()

    fun isNew(sbn: StatusBarNotification): Boolean {
        val extras = sbn.notification.extras
        val showsProgress = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0 ||
            extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        return isNew(
            key = sbn.key,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            changesOften = sbn.isOngoing || showsProgress
        )
    }

    @Synchronized
    fun isNew(key: String, title: String?, text: String?, changesOften: Boolean): Boolean {
        if (changesOften) return ongoing.put(key, Unit) == null
        val time = now()
        val previous = recent.put("$key|${title.hashCode()}|${text.hashCode()}", time)
        return previous == null || time - previous > WINDOW_MS
    }

    @Synchronized
    fun onRemoved(key: String) {
        ongoing.remove(key)
    }

    private class LruKeys<V> : LinkedHashMap<String, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, V>) = size > 500
    }

    private companion object {
        const val WINDOW_MS = 30_000L
    }
}
