package com.omniguard.app

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GuardZone
import com.omnimonitor.app.feature.lockout.OtaUpdateManager
import com.omnimonitor.app.feature.lockout.ProtectionHeartbeat
import com.omnimonitor.app.feature.lockout.SelfProtection
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class GuardBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    runCatching { SelfProtection.onDeviceOwnerChanged(context.applicationContext) }
                } finally {
                    pending?.finish()
                }
            }
            return
        }
        if (action == Intent.ACTION_TIMEZONE_CHANGED) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    runCatching {
                        GuardZone.onPhoneZoneChanged(context, TrustedTimeClock.now(context = context).trustedUtcMs)
                        GuardWidgetProvider.requestUpdate(context)
                    }
                } finally {
                    pending?.finish()
                }
            }
            return
        }
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_USER_UNLOCKED
        ) {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && um != null && !um.isUserUnlocked) {
                return
            }
            // Marks the start of this boot as covered. Without it, the time until the first tick counts as a gap.
            ProtectionHeartbeat.beat(context)
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                        OtaUpdateManager.onPackageReplacedCleanup(context)
                    }
                    GameLockoutCoordinator.reconcileChangedPackages(context)
                    GuardSyncWorker.schedule(context)
                    // Android allows this start because of the broadcast itself.
                    val started = runCatching {
                        context.startForegroundService(Intent(context, GuardMonitorService::class.java))
                    }.isSuccess
                    if (!started) GuardServiceStarter.reportStopped(context)
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
