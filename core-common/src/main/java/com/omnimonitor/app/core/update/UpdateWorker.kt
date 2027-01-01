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
 * The daily check for a new release, on any network. When the download has to wait, a second run starts as soon as
 * the phone is on Wi-Fi. Each app has its own subclass, because Android starts workers by their class.
 */
abstract class UpdateWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    protected abstract val updater: ReleaseUpdater
    protected abstract val schedule: Schedule

    override suspend fun doWork(): Result {
        if (updater.updateInBackground(applicationContext)) return Result.success()
        if (WIFI_TAG in tags) return Result.retry() // Wi-Fi was gone again.
        schedule.runOnWifi(applicationContext)
        return Result.success()
    }

    abstract class Schedule(private val updater: () -> ReleaseUpdater, private val worker: Class<out UpdateWorker>, val workName: String) {
        /** Starts or stops the daily check, as the owner chose. */
        fun sync(context: Context) {
            val manager = WorkManager.getInstance(context)
            if (!updater().isAutoUpdateEnabled(context)) {
                manager.cancelUniqueWork(workName)
                manager.cancelUniqueWork(wifiWorkName)
                return
            }
            val request = PeriodicWorkRequest.Builder(worker, 24, TimeUnit.HOURS)
                .setConstraints(constraints(NetworkType.CONNECTED))
                .build()
            // UPDATE, because older versions asked for Wi-Fi here. It does not start the 24 hours anew.
            manager.enqueueUniquePeriodicWork(workName, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        internal fun runOnWifi(context: Context) {
            val request = OneTimeWorkRequest.Builder(worker).addTag(WIFI_TAG).setConstraints(constraints(NetworkType.UNMETERED)).build()
            WorkManager.getInstance(context).enqueueUniqueWork(wifiWorkName, ExistingWorkPolicy.KEEP, request)
        }

        val wifiWorkName get() = "${workName}_wifi"

        private fun constraints(network: NetworkType) =
            Constraints.Builder().setRequiredNetworkType(network).setRequiresBatteryNotLow(true).build()
    }

    companion object {
        const val WIFI_TAG = "update_on_wifi"
    }
}
