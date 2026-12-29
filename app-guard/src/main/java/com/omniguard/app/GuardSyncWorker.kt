package com.omniguard.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.RemoteRelayClient
import java.util.concurrent.TimeUnit

class GuardSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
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
