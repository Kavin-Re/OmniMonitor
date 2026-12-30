package com.omniguard.app

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.omnimonitor.app.telemetry.notifications.NotificationSnoozeRegistry

/**
 * Dual-purpose optional listener:
 * 1) Cancels/snoozes notifications from locked packages (`NotificationSnoozeRegistry.snoozedPackages`)
 *    to close notification-shade inline-reply bypasses.
 * 2) Observes `MediaSessionManager` `STATE_PLAYING` sessions for YouTube/Spotify background playback.
 */
class GuardNotificationListenerService : NotificationListenerService() {
    private var mediaSessionManager: MediaSessionManager? = null
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        updateActivePlayback(controllers)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            mediaSessionManager = mgr
            val cn = ComponentName(this, GuardNotificationListenerService::class.java)
            mgr?.addOnActiveSessionsChangedListener(sessionsListener, cn)
            updateActivePlayback(mgr?.getActiveSessions(cn))
        }
    }

    override fun onListenerDisconnected() {
        runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        activePlayingPackages = emptySet()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return
        if (pkg in NotificationSnoozeRegistry.snoozedPackages) {
            runCatching { cancelNotification(sbn.key) }
        }
    }

    private fun updateActivePlayback(controllers: List<MediaController>?) {
        activePlayingPackages = controllers.orEmpty()
            .filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            .mapNotNull { it.packageName }
            .toSet()
    }

    companion object {
        @Volatile
        var activePlayingPackages: Set<String> = emptySet()
            private set
    }
}
