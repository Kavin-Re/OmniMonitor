package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles 1-tap "Approve +Xm" / "Give +5m" notification actions on the Primary Phone
 * and immediately flushes the signed pass over home Wi-Fi P2P / Relay.
 */
class TimeRequestActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_APPROVE_TIME) return
        val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (notifId != 0) nm?.cancel(notifId)

        if (minutes > 0 && ParentCommandEngine.getRole(context) == DeviceRole.ADULT_PARENT) {
            ParentCommandEngine.grantExtraTimeFromPrimary(context, minutes)
        } else {
            ParentCommandEngine.clearPendingChildRequest(context)
        }
    }

    companion object {
        const val ACTION_APPROVE_TIME = "com.omnimonitor.app.ACTION_APPROVE_TIME_REQUEST"
        const val EXTRA_MINUTES = "extra_minutes"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}
