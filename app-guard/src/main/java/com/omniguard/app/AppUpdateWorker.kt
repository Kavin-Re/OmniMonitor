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
        if (!AppUpdateManager.isAutoUpdateEnabled(applicationContext)) {
            return Result.success()
        }
        val check = AppUpdateManager.checkForUpdate(applicationContext)
        if (check is AppUpdateManager.UpdateCheckResult.Available) {
            AppUpdateManager.downloadAndInstall(
                context = applicationContext,
                release = check.release,
                userInitiated = false
            )
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "omniguard_daily_auto_update"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<AppUpdateWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
