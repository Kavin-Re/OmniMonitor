package com.omniguard.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.OtaUpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class GuardBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_USER_UNLOCKED
        ) {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && um != null && !um.isUserUnlocked) {
                return
            }
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                        OtaUpdateManager.onPackageReplacedCleanup(context)
                    }
                    GameLockoutCoordinator.reconcileChangedPackages(context)
                    GuardSyncWorker.schedule(context)
                    val svc = Intent(context, GuardMonitorService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        runCatching { context.startForegroundService(svc) }
                    } else {
                        runCatching { context.startService(svc) }
                    }
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
