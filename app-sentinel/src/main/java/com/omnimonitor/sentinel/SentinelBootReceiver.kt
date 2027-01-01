package com.omnimonitor.sentinel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class SentinelBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            SentinelScanWorker.schedule(context)
            AppUpdateWorker.sync(context)
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) AppUpdater.onPackageReplaced(context)
            if (SentinelMonitorService.isEnabled(context)) {
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, SentinelMonitorService::class.java)
                    )
                }
            }
        }
    }
}
