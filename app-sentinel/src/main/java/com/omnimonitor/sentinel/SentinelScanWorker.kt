package com.omnimonitor.sentinel

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class SentinelScanWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val report = ScanRepository.get(applicationContext).runScan()
        return when {
            report.failedSteps.isEmpty() -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> Result.failure() // The next hourly run still happens.
        }
    }

    companion object {
        private const val WORK_NAME = "atis_periodic_scan"
        private const val MAX_RETRIES = 3

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SentinelScanWorker>(60, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
