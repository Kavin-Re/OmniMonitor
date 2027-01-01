package com.omniguard.app

import android.app.Notification
import android.os.SystemClock
import android.service.notification.StatusBarNotification

/**
 * Calls that only their own app rings for, such as WhatsApp, Telegram or Meet, and calls on a silent phone. Android's
 * call state may not know about them, but their notification does.
 */
class IncomingCallNotices {
    private val since = mutableMapOf<String, Long>()

    @Synchronized
    fun onPosted(sbn: StatusBarNotification, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        // The same notification turns into the running call once it is answered.
        if (isIncoming(sbn.notification)) since.getOrPut(sbn.key) { nowElapsedMs } else since.remove(sbn.key)
    }

    @Synchronized
    fun onRemoved(key: String) {
        since.remove(key)
    }

    @Synchronized
    fun clear() = since.clear()

    /** An app that forgets to take its notification away must not pause the limits for longer than a phone rings. */
    @Synchronized
    fun isRinging(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        since.values.any { nowElapsedMs - it in 0 until MAX_RING_MS }

    private fun isIncoming(notification: Notification): Boolean {
        if (notification.category != Notification.CATEGORY_CALL) return false
        // Written by Notification.CallStyle since Android 12. Older apps ring with a full-screen page.
        val type = notification.extras?.getInt(EXTRA_CALL_TYPE, 0) ?: 0
        return if (type != 0) type == CALL_TYPE_INCOMING else notification.fullScreenIntent != null
    }

    companion object {
        const val MAX_RING_MS = 90_000L
        private const val EXTRA_CALL_TYPE = "android.callType"
        private const val CALL_TYPE_INCOMING = 1
    }
}
