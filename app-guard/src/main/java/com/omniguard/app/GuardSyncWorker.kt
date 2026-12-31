package com.omniguard.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.DailyWrapUpNotifier
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.FamilyInbox
import com.omnimonitor.app.feature.lockout.FamilyOutbox
import com.omnimonitor.app.feature.lockout.GrantsLedger
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import com.omnimonitor.app.feature.lockout.WifiP2pSyncManager
import java.util.concurrent.TimeUnit

class GuardSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        GuardServiceStarter.ensureRunning(applicationContext)
        runCatching {
            val db = AppDatabase.getInstance(applicationContext)
            val cutoff = TrustedTimeClock.now(context = applicationContext).trustedUtcMs - 30L * 86_400_000L
            db.lockDao().pruneOldUsageJournal(cutoff)
            db.lockDao().pruneOldLockEvents(cutoff)
            FamilyOutbox.prune(applicationContext, cutoff)
            GrantsLedger.prune(applicationContext, cutoff)
        }
        if (inputData.getBoolean("flush_p2p", false)) {
            WifiP2pSyncManager.flushNow(applicationContext)
        }
        runCatching { GameLockoutCoordinator.tickEnforcement(applicationContext) }
        runCatching { DailyWrapUpNotifier.check(applicationContext) }
        runCatching { FamilyInbox.syncWithRelay(applicationContext) }
        return Result.success()
    }

    /** Below Android 12 an expedited request runs as a foreground service, which needs a notification. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(SYNC_CHANNEL_ID, "Family sync", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, SYNC_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Syncing with the paired phone")
            .setOngoing(true)
            .build()
        return ForegroundInfo(SYNC_NOTIFICATION_ID, notification)
    }

    companion object {
        private const val SYNC_CHANNEL_ID = "omniguard_sync"
        private const val SYNC_NOTIFICATION_ID = 4102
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
