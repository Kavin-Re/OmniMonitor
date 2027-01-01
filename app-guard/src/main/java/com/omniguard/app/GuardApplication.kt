package com.omniguard.app

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.resilience.SelfCrashGuard
import com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import com.omnimonitor.app.feature.lockout.WebFilterWatch
import com.omnimonitor.app.feature.lockout.WebGameBlocking

class GuardApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SelfCrashGuard.install(this, surviveShellCrash = true)
        TrustedTimeClock.install(this)
        WebGameBlocking.install(this)
        WebFilterWatch.install()
        OmniNotificationRouter.launchIntentFactory = { ctx, targetRoute ->
            Intent(ctx, GuardMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", targetRoute)
            }
        }
        OmniNotificationRouter.timeRequestActionProvider = OmniNotificationRouter.TimeRequestActionProvider { ctx, minutes, notifId, reqCode, peerId ->
            val intent = Intent(ctx, TimeRequestActionReceiver::class.java).apply {
                action = TimeRequestActionReceiver.ACTION_APPROVE_TIME
                putExtra(TimeRequestActionReceiver.EXTRA_MINUTES, minutes)
                putExtra(TimeRequestActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                putExtra(TimeRequestActionReceiver.EXTRA_SENDER, peerId)
            }
            PendingIntent.getBroadcast(
                ctx,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        GuardSyncWorker.schedule(this)
        AppUpdateWorker.sync(this)
    }
}
