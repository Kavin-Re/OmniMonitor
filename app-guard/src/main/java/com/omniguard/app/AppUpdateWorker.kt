package com.omniguard.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.omnimonitor.app.feature.lockout.AppUpdateManager
import java.util.concurrent.TimeUnit

/**
 * Daily background check for signed OmniGuard GitHub Releases.
 * Silently installs when Device Owner; posts a 1-tap install notification otherwise.
 */
class AppUpdateWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        AppUpdateManager.updateInBackground(applicationContext)
        return Result.success()
    }

    companion object {
        internal const val WORK_NAME = "omniguard_daily_auto_update"

        /** Starts or stops the daily check, as the owner chose. */
        fun sync(context: Context) {
            val manager = WorkManager.getInstance(context)
            if (!AppUpdateManager.isAutoUpdateEnabled(context)) {
                manager.cancelUniqueWork(WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<AppUpdateWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
