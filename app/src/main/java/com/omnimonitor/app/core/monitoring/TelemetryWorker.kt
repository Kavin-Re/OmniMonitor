package com.omnimonitor.app.core.monitoring

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.core.history.HistoryKeeper
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

class TelemetryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            if (com.omnimonitor.app.core.resilience.SelfCrashGuard.safeModeActive) {
                return Result.success()
            }
            val ctx = applicationContext
            val db = AppDatabase.getInstance(ctx)
            val prefs = DataPlanPreferences(ctx)
            val repo = TimelineRepository(ctx, db, prefs)

            runCatching { repo.ingestUsageEventsSinceCheckpoint() }

            // Recording and alerts happen inside the hub, once per process whoever asks.
            TelemetryHub.get(ctx).current(maxAgeMs = 60_000L)
            HistoryKeeper(ctx, db).runIfDue(System.currentTimeMillis(), prefs.settings.first().notificationRetentionDays)
            runCatching {
                // The checkpoint only happens once the result is read.
                db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "omnimonitor_periodic_telemetry"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<TelemetryWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
