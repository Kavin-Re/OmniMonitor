package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles 1-tap "Approve +Xm" / "Give +5m" notification actions on the Primary Phone
 * and immediately flushes the signed pass over home Wi-Fi P2P / BLE / Relay without
 * calling background startForegroundService.
 */
class TimeRequestActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_APPROVE_TIME) return
        val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (notifId != 0) nm?.cancel(notifId)

        val appCtx = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val tag = ChildPhone.of(intent.getStringExtra(EXTRA_SENDER).orEmpty()).tag
                if (minutes > 0 && ParentCommandEngine.getRole(appCtx) == DeviceRole.ADULT_PARENT) {
                    val sent = FamilyCommands.enqueue(
                        appCtx, ParentCommandType.GRANT_PASS, minutes.coerceIn(1, 240), FamilyCommands.targetFor(appCtx, tag)
                    )
                    if (sent is SentCommand.Refused) {
                        OmniNotificationRouter.post(
                            context = appCtx, tier = NotificationTier.P1_ACTION_REQUIRED, dedupKey = "request_refused_$tag",
                            title = "The time was not sent", body = "${ChildPhone.labelOf(tag)}: ${sent.reason}", targetRoute = "lockout"
                        )
                        return@launch
                    }
                    runCatching { FamilyOutbox.pushToRelay(appCtx) }
                    com.omniguard.app.GuardSyncWorker.enqueueExpeditedFlush(appCtx)
                }
                ParentCommandEngine.clearPendingChildRequest(appCtx, tag)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_APPROVE_TIME = "com.omnimonitor.app.ACTION_APPROVE_TIME_REQUEST"
        const val EXTRA_SENDER = "extra_sender"
        const val EXTRA_MINUTES = "extra_minutes"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}
