package com.omnimonitor.app.core.monitoring

import android.content.Context
import android.provider.Settings
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CollectorCoverageEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.database.entity.MonitoringSessionEntity
import com.omnimonitor.app.core.timeline.TimeUtils

class TelemetryIngestion(
    private val context: Context,
    private val db: AppDatabase
) {
    suspend fun recordBootSessionIfNeeded() {
        val bootId = TimeUtils.bootId()
        val now = TimeUtils.nowUtcMs()
        val elapsed = TimeUtils.elapsedMs()
        val bootCount = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Exception) {
            0
        }
        db.sprint0Dao().insertBootSession(
            BootSessionEntity(
                bootId = bootId,
                bootCount = bootCount,
                firstSeenUtc = now,
                bootTimeApproxUtc = (now - elapsed).coerceAtLeast(0L)
            )
        )
    }

    suspend fun recordCoverage(collectorName: String, status: String, detail: String) {
        val now = TimeUtils.nowUtcMs()
        val isOk = status.equals("OK", ignoreCase = true) || status.equals("ACTIVE", ignoreCase = true)
        db.sprint0Dao().insertCoverage(
            CoverageLedgerEntity(
                timestampUtc = now,
                bootId = TimeUtils.bootId(),
                collectorName = collectorName,
                status = status,
                detail = detail
            )
        )
        db.sprint0Dao().upsertCollectorCoverage(
            CollectorCoverageEntity(
                collectorName = collectorName,
                lastRunUtc = now,
                lastSuccessUtc = if (isOk) now else null,
                failureCount = if (isOk) 0 else 1,
                status = status,
                lastError = if (isOk) null else detail
            )
        )
    }

    suspend fun startMonitoringSession(sessionType: String): Long {
        return db.sprint0Dao().insertMonitoringSession(
            MonitoringSessionEntity(
                sessionType = sessionType,
                startTimestampUtc = TimeUtils.nowUtcMs(),
                bootId = TimeUtils.bootId(),
                status = "ACTIVE"
            )
        )
    }

    suspend fun endMonitoringSession(id: Long, status: String = "STOPPED") {
        db.sprint0Dao().closeMonitoringSession(id, TimeUtils.nowUtcMs(), status)
    }
}
