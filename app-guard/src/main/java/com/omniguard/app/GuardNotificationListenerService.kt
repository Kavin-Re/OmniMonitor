package com.omniguard.app

import android.content.ComponentName
import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.omnimonitor.app.telemetry.notifications.NotificationSnoozeRegistry

/**
 * Dual-purpose optional listener:
 * 1) Cancels/snoozes notifications from locked packages (`NotificationSnoozeRegistry.snoozedPackages`)
 *    to close notification-shade inline-reply bypasses.
 * 2) Observes `MediaSessionManager` `STATE_PLAYING` sessions for YouTube/Spotify background playback,
 *    and pauses the ones that belong to locked apps.
 */
class GuardNotificationListenerService : NotificationListenerService() {
    private var mediaSessionManager: MediaSessionManager? = null
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        tracker.follow(controllers.orEmpty())
    }
    private val tracker = MediaPlaybackTracker { activePlayingPackages = it }
    private var focusRequest: AudioFocusRequest? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            mediaSessionManager = mgr
            val cn = ComponentName(this, GuardNotificationListenerService::class.java)
            mgr?.addOnActiveSessionsChangedListener(sessionsListener, cn)
            tracker.follow(mgr?.getActiveSessions(cn).orEmpty())
            instance = this
        }
    }

    override fun onListenerDisconnected() {
        runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        if (instance === this) instance = null
        tracker.stop()
        holdAudioFocus(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return
        if (pkg in NotificationSnoozeRegistry.snoozedPackages) {
            runCatching { cancelNotification(sbn.key) }
        }
    }

    private fun pauseLocked(lockedPackages: Set<String>) {
        // An app that ignores pause usually still stops when another app takes the audio focus.
        holdAudioFocus(tracker.pause(lockedPackages).isNotEmpty())
    }

    @Synchronized
    private fun holdAudioFocus(hold: Boolean) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val current = focusRequest
        if (hold && current == null) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).build()
            runCatching { audio.requestAudioFocus(request) }
            focusRequest = request
        } else if (!hold && current != null) {
            runCatching { audio.abandonAudioFocusRequest(current) }
            focusRequest = null
        }
    }

    companion object {
        @Volatile
        var activePlayingPackages: Set<String> = emptySet()
            private set

        @Volatile
        private var instance: GuardNotificationListenerService? = null

        /** Pauses audio from locked apps. Does nothing without notification access. */
        fun pausePlayback(lockedPackages: Set<String>) {
            instance?.pauseLocked(lockedPackages)
        }
    }
}
