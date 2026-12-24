package com.omnimonitor.app.core.monitoring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val appCtx = context.applicationContext
            TelemetryWorker.schedule(appCtx)
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    GameLockoutCoordinator.tickEnforcement(appCtx)
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
