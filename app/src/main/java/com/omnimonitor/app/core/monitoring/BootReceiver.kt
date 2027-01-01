package com.omnimonitor.app.core.monitoring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.omnimonitor.app.core.update.AppUpdateWorker
import com.omnimonitor.app.core.update.AppUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val appCtx = context.applicationContext
            TelemetryWorker.schedule(appCtx)
            AppUpdateWorker.sync(appCtx)
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) AppUpdater.onPackageReplaced(appCtx)
            // Android lets an app start such services for a moment after these two events.
            LiveMonitorControl.resume(appCtx)
            val pending: PendingResult? = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val db = com.omnimonitor.app.core.database.AppDatabase.getInstance(appCtx)
                    runCatching {
                        TelemetryIngestion(appCtx, db).recordBootSessionIfNeeded()
                    }
                } finally {
                    pending?.finish()
                }
            }
        }
    }
}
