package com.omnimonitor.app.core.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Periodic check and background download for a new release, on any network (Wi-Fi or mobile data).
 * Each app has its own subclass, because Android starts workers by their class.
 */
abstract class UpdateWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    protected abstract val updater: ReleaseUpdater
    protected abstract val schedule: Schedule

    override suspend fun doWork(): Result {
        updater.updateInBackground(applicationContext)
        return Result.success()
    }

    abstract class Schedule(private val updater: () -> ReleaseUpdater, private val worker: Class<out UpdateWorker>, val workName: String) {
        /** Starts or stops the periodic check, as the owner chose. */
        fun sync(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork(wifiWorkName)
            if (!updater().isAutoUpdateEnabled(context)) {
                manager.cancelUniqueWork(workName)
                return
            }
            val request = PeriodicWorkRequest.Builder(worker, CHECK_INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints(NetworkType.CONNECTED))
                .build()
            manager.enqueueUniquePeriodicWork(workName, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        val wifiWorkName get() = "${workName}_wifi"

        private fun constraints(network: NetworkType) =
            Constraints.Builder().setRequiredNetworkType(network).setRequiresBatteryNotLow(true).build()
    }

    companion object {
        const val CHECK_INTERVAL_HOURS = 6L
    }
}
