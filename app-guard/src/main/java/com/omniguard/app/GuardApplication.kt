package com.omniguard.app

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.resilience.SelfCrashGuard
import com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver
import com.omnimonitor.app.feature.lockout.TrustedTimeClock

class GuardApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SelfCrashGuard.install(this)
        TrustedTimeClock.install(this)
        OmniNotificationRouter.launchIntentFactory = { ctx, targetRoute ->
            Intent(ctx, GuardMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", targetRoute)
            }
        }
        OmniNotificationRouter.timeRequestActionProvider = OmniNotificationRouter.TimeRequestActionProvider { ctx, minutes, notifId, reqCode ->
            val intent = Intent(ctx, TimeRequestActionReceiver::class.java).apply {
                action = TimeRequestActionReceiver.ACTION_APPROVE_TIME
                putExtra(TimeRequestActionReceiver.EXTRA_MINUTES, minutes)
                putExtra(TimeRequestActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
            }
            PendingIntent.getBroadcast(
                ctx,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        GuardSyncWorker.schedule(this)
    }
}
