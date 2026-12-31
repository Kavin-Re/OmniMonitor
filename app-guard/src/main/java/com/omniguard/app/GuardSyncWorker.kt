package com.omniguard.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.BleP2pSyncManager
import com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GrantsLedger
import com.omnimonitor.app.feature.lockout.OtaUpdateManager
import com.omnimonitor.app.feature.lockout.RemoteRelayClient
import com.omnimonitor.app.feature.lockout.WifiP2pSyncManager
import java.util.concurrent.TimeUnit

class GuardSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!GuardMonitorService.isRunning.value) {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val canStartBg = DeviceOwnerEnforcer.isDeviceOwner(applicationContext) ||
                Settings.canDrawOverlays(applicationContext) ||
                pm?.isIgnoringBatteryOptimizations(applicationContext.packageName) == true
            if (canStartBg) {
                val svc = Intent(applicationContext, GuardMonitorService::class.java)
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        applicationContext.startForegroundService(svc)
                    } else {
                        applicationContext.startService(svc)
                    }
                }
            }
        }
        runCatching {
            val db = AppDatabase.getInstance(applicationContext)
            val cutoff = System.currentTimeMillis() - 30L * 86_400_000L
            db.lockDao().pruneOldUsageJournal(cutoff)
            db.lockDao().pruneOldLockEvents(cutoff)
            db.meshDao().pruneSentOutbox(cutoff)
            GrantsLedger.prune(applicationContext, cutoff)
        }
        if (inputData.getBoolean("flush_p2p", false)) {
            runCatching { WifiP2pSyncManager.triggerImmediateFlush(applicationContext) }
            runCatching { BleP2pSyncManager(applicationContext).startSyncSession(lowLatency = true) }
        }
        runCatching { OtaUpdateManager.downloadAndInstallPendingIfAny(applicationContext) }
        runCatching { GameLockoutCoordinator.tickEnforcement(applicationContext) }
        runCatching {
            val tokens = RemoteRelayClient.pollTokens(applicationContext)
            tokens.forEach { token ->
                GameLockoutCoordinator.applySignedParentCommand(applicationContext, token)
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "omniguard_periodic_sync"

        fun enqueueImmediate(context: Context) {
            WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<GuardSyncWorker>().build())
        }

        fun enqueueExpeditedFlush(context: Context) {
            val req = OneTimeWorkRequestBuilder<GuardSyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf("flush_p2p" to true))
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<GuardSyncWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
