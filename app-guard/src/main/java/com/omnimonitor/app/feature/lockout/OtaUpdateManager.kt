package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import java.io.File

/** Cleans up after an update that was installed by hand. */
object OtaUpdateManager {
    suspend fun onPackageReplacedCleanup(context: Context) {
        val otaDir = File(context.filesDir, "ota")
        if (otaDir.exists()) otaDir.deleteRecursively()
        val now = System.currentTimeMillis()
        runCatching {
            AppDatabase.getInstance(context).lockDao().insertLockEvent(
                LockEventEntity(
                    timestampUtc = now,
                    elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    bootId = "ota",
                    ruleId = null,
                    packageName = context.packageName,
                    userSerial = 0,
                    eventType = "OTA_SUCCEEDED",
                    detail = "Package replaced & OTA staging cleaned",
                    metadataJson = null
                )
            )
        }
    }
}
