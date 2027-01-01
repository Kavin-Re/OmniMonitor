package com.omnimonitor.app.core.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * One kind of notification, as the user sees it in Android's settings. Each app lists all of its own in one place:
 * `GuardChannels`, `MonitorChannels` and `SentinelChannels`. [NotificationTier] and [CoreChannels] are for all apps.
 */
data class AlertChannel(
    val id: String,
    val name: String,
    val importance: Int,
    val silent: Boolean = false,
    val badge: Boolean = true,
    val group: String? = null,
    /** Takes the messages during quiet hours, when [quietHoursOn] says that the user wants them. */
    val quiet: AlertChannel? = null,
    val quietHoursOn: (Context) -> Boolean = { false }
) {
    /** Creating it again only changes the name. The user's own settings stay. Returns the ID for the builder. */
    fun ensure(context: Context): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(id)?.name?.toString() != name) {
            manager.createNotificationChannel(
                NotificationChannel(id, name, importance).apply {
                    setShowBadge(badge)
                    if (silent) {
                        setSound(null, null)
                        enableVibration(false)
                    }
                }
            )
        }
        return id
    }

    /** False when nothing of this kind can be seen: no permission, all switched off, or only this channel. */
    fun canShow(context: Context): Boolean {
        ensure(context)
        return NotificationAccess.isChannelOn(context, id)
    }
}

object CoreChannels {
    val VPN = AlertChannel("omnimonitor_vpn", "Local Firewall VPN", NotificationManager.IMPORTANCE_LOW)
    val ALL = NotificationTier.entries.map { it.channel } + VPN
}
