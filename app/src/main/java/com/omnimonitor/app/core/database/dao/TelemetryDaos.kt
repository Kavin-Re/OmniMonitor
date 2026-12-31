package com.omnimonitor.app.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CapabilitySnapshotEntity
import com.omnimonitor.app.core.database.entity.ChargeSessionEntity
import com.omnimonitor.app.core.database.entity.CollectorCoverageEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.database.entity.IntelligenceInsightEntity
import com.omnimonitor.app.core.database.entity.MonitoringSessionEntity
import com.omnimonitor.app.core.database.entity.NetworkSampleEntity
import com.omnimonitor.app.core.database.entity.NotificationRecordEntity
import com.omnimonitor.app.core.database.entity.ScreenEventEntity
import com.omnimonitor.app.core.database.entity.SignalDeadzoneEntity
import com.omnimonitor.app.core.database.entity.TimelineNoteEntity
import com.omnimonitor.app.core.database.entity.UsageEventEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TimelineDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDeviceEvent(event: DeviceEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDeviceEvents(events: List<DeviceEventEntity>): List<Long>

    @Query(
        """
        SELECT * FROM device_events
        WHERE timestampUtc BETWEEN :startUtc AND :endUtc
        ORDER BY timestampUtc DESC, id DESC
        LIMIT :limit
        """
    )
    suspend fun queryBetween(startUtc: Long, endUtc: Long, limit: Int = 500): List<DeviceEventEntity>

    @Query(
        """
        SELECT * FROM device_events
        WHERE timestampUtc >= :startUtc AND (timestampUtc < :beforeUtc OR (timestampUtc = :beforeUtc AND id < :beforeId))
        ORDER BY timestampUtc DESC, id DESC
        LIMIT :limit
        """
    )
    suspend fun queryOlder(startUtc: Long, beforeUtc: Long, beforeId: Long, limit: Int): List<DeviceEventEntity>

    @Query("SELECT * FROM device_events ORDER BY timestampUtc DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<DeviceEventEntity>>

    @Query("SELECT COUNT(*) FROM device_events")
    fun observeTotalCount(): Flow<Int>
}

@Dao
interface SampleDao {
    @Insert
    suspend fun insertBatterySample(sample: BatterySampleEntity): Long

    @Insert
    suspend fun insertNetworkSample(sample: NetworkSampleEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUsageEvents(events: List<UsageEventEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertScreenEvents(events: List<ScreenEventEntity>): List<Long>

    @Insert
    suspend fun insertHotspotSession(session: HotspotSessionEntity): Long

    @Query(
        """
        UPDATE hotspot_sessions
        SET endTimestampUtc = :endUtc, stateLabel = :stateLabel, tetheringBytesDelta = :bytesDelta
        WHERE id = :sessionId
        """
    )
    suspend fun closeHotspotSession(
        sessionId: Long,
        endUtc: Long,
        stateLabel: String,
        bytesDelta: Long?
    )

    @Query("SELECT * FROM hotspot_sessions WHERE endTimestampUtc IS NULL AND bootId = :bootId ORDER BY id DESC LIMIT 1")
    suspend fun openHotspotSession(bootId: String): HotspotSessionEntity?

    /** Ends sessions that the phone or the app was too dead to end, at the last sign of life of that start-up. */
    @Query(
        """
        UPDATE hotspot_sessions SET stateLabel = 'INTERRUPTED', tetheringBytesDelta = NULL, endTimestampUtc = MAX(startTimestampUtc,
            COALESCE((SELECT MAX(timestampUtc) FROM battery_samples WHERE battery_samples.bootId = hotspot_sessions.bootId), 0))
        WHERE endTimestampUtc IS NULL AND id IS NOT :keepId
        """
    )
    suspend fun closeInterruptedHotspotSessions(keepId: Long?)

    @Query("SELECT * FROM hotspot_sessions ORDER BY startTimestampUtc DESC LIMIT 50")
    fun observeHotspotSessions(): Flow<List<HotspotSessionEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNotificationRecord(record: NotificationRecordEntity): Long

    @Query(
        """
        SELECT * FROM battery_samples
        WHERE timestampUtc BETWEEN :startUtc AND :endUtc
        ORDER BY timestampUtc ASC
        """
    )
    suspend fun batteryBetween(startUtc: Long, endUtc: Long): List<BatterySampleEntity>

    @Query(
        """
        SELECT * FROM network_samples
        WHERE timestampUtc BETWEEN :startUtc AND :endUtc
        ORDER BY timestampUtc ASC
        """
    )
    suspend fun networkBetween(startUtc: Long, endUtc: Long): List<NetworkSampleEntity>

    @Query(
        """
        SELECT * FROM usage_events
        WHERE timestampUtc BETWEEN :startUtc AND :endUtc
        ORDER BY timestampUtc DESC
        """
    )
    suspend fun usageBetween(startUtc: Long, endUtc: Long): List<UsageEventEntity>

    @Query(
        """
        SELECT * FROM screen_events
        WHERE timestampUtc BETWEEN :startUtc AND :endUtc
        ORDER BY timestampUtc DESC
        """
    )
    suspend fun screenBetween(startUtc: Long, endUtc: Long): List<ScreenEventEntity>

    @Query(
        """
        SELECT * FROM notification_records
        WHERE timestampUtc BETWEEN :startUtc AND :endUtc
        ORDER BY timestampUtc DESC
        """
    )
    suspend fun notificationsBetween(startUtc: Long, endUtc: Long): List<NotificationRecordEntity>

    @Query("SELECT * FROM battery_samples ORDER BY timestampUtc DESC LIMIT :limit")
    suspend fun recentBatterySamples(limit: Int = 60): List<BatterySampleEntity>

    @Query("SELECT * FROM notification_records ORDER BY timestampUtc DESC LIMIT :limit")
    fun observeNotificationRecords(limit: Int = 100): Flow<List<NotificationRecordEntity>>

    @Transaction
    suspend fun recordBatteryWithEvent(
        sample: BatterySampleEntity,
        event: DeviceEventEntity,
        timelineDao: TimelineDao
    ) {
        insertBatterySample(sample)
        timelineDao.insertDeviceEvent(event)
    }

    @Transaction
    suspend fun recordUsageBatchWithEvents(
        usage: List<UsageEventEntity>,
        screen: List<ScreenEventEntity>,
        timelineEvents: List<DeviceEventEntity>,
        timelineDao: TimelineDao
    ) {
        if (usage.isNotEmpty()) insertUsageEvents(usage)
        if (screen.isNotEmpty()) insertScreenEvents(screen)
        if (timelineEvents.isNotEmpty()) timelineDao.insertDeviceEvents(timelineEvents)
    }
}

@Dao
interface Sprint0Dao {
    @Insert
    suspend fun insertCoverage(entry: CoverageLedgerEntity): Long

    @Query("SELECT * FROM coverage_ledger ORDER BY timestampUtc DESC LIMIT :limit")
    fun observeCoverage(limit: Int = 50): Flow<List<CoverageLedgerEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBootSession(session: BootSessionEntity): Long

    @Query("SELECT * FROM boot_sessions ORDER BY firstSeenUtc DESC LIMIT 20")
    fun observeBootSessions(): Flow<List<BootSessionEntity>>

    @Insert
    suspend fun insertCapabilitySnapshot(snapshot: CapabilitySnapshotEntity): Long

    @Insert
    suspend fun insertMonitoringSession(session: MonitoringSessionEntity): Long

    @Query("UPDATE monitoring_sessions SET endTimestampUtc = :endUtc, status = :status WHERE id = :id")
    suspend fun closeMonitoringSession(id: Long, endUtc: Long, status: String)

    @Insert
    suspend fun insertInsights(insights: List<IntelligenceInsightEntity>)

    @Query("DELETE FROM intelligence_insights WHERE ruleId IN (:ruleIds)")
    suspend fun deleteInsightsByRuleIds(ruleIds: List<String>)

    @androidx.room.Transaction
    suspend fun upsertInsights(insights: List<IntelligenceInsightEntity>) {
        if (insights.isEmpty()) return
        deleteInsightsByRuleIds(insights.map { it.ruleId })
        insertInsights(insights)
    }

    @Query("SELECT * FROM intelligence_insights ORDER BY ruleId ASC")
    fun observeInsights(): Flow<List<IntelligenceInsightEntity>>

    @Insert
    suspend fun insertCollectorCoverage(entry: CollectorCoverageEntity)

    @Query("UPDATE collector_coverage SET lastRunUtc = :lastRunUtc, lastSuccessUtc = COALESCE(:lastSuccessUtc, lastSuccessUtc), failureCount = CASE WHEN :lastSuccessUtc IS NULL THEN failureCount + 1 ELSE 0 END, status = :status, lastError = :lastError WHERE collectorName = :collectorName")
    suspend fun updateCollectorCoverage(
        collectorName: String,
        lastRunUtc: Long,
        lastSuccessUtc: Long?,
        status: String,
        lastError: String?
    ): Int

    /** A run without [CollectorCoverageEntity.lastSuccessUtc] counts as a failure and keeps the last success. */
    @androidx.room.Transaction
    suspend fun upsertCollectorCoverage(entry: CollectorCoverageEntity) {
        val updated = updateCollectorCoverage(
            collectorName = entry.collectorName,
            lastRunUtc = entry.lastRunUtc,
            lastSuccessUtc = entry.lastSuccessUtc,
            status = entry.status,
            lastError = entry.lastError
        )
        if (updated == 0) {
            insertCollectorCoverage(entry)
        }
    }

    @Query("SELECT * FROM collector_coverage ORDER BY collectorName ASC")
    fun observeCollectorCoverage(): Flow<List<CollectorCoverageEntity>>

    @Insert
    suspend fun insertChargeSession(session: ChargeSessionEntity): Long

    @Query("UPDATE charge_sessions SET endTimestampUtc = :endUtc, endPercent = :endPct WHERE id = :id")
    suspend fun closeChargeSession(id: Long, endUtc: Long, endPct: Int)

    @Query("SELECT * FROM charge_sessions WHERE endTimestampUtc IS NULL AND bootId = :bootId ORDER BY id DESC LIMIT 1")
    suspend fun openChargeSession(bootId: String): ChargeSessionEntity?

    @Query(
        """
        UPDATE charge_sessions SET
            endPercent = (SELECT levelPercent FROM battery_samples WHERE battery_samples.bootId = charge_sessions.bootId
                ORDER BY timestampUtc DESC LIMIT 1),
            endTimestampUtc = MAX(startTimestampUtc,
                COALESCE((SELECT MAX(timestampUtc) FROM battery_samples WHERE battery_samples.bootId = charge_sessions.bootId), 0))
        WHERE endTimestampUtc IS NULL AND id IS NOT :keepId
        """
    )
    suspend fun closeInterruptedChargeSessions(keepId: Long?)

    @Query("SELECT * FROM charge_sessions ORDER BY startTimestampUtc DESC LIMIT 30")
    fun observeChargeSessions(): Flow<List<ChargeSessionEntity>>

    @Insert
    suspend fun insertTimelineNote(note: TimelineNoteEntity): Long

    @Query("SELECT * FROM timeline_notes ORDER BY timestampUtc DESC LIMIT 50")
    fun observeTimelineNotes(): Flow<List<TimelineNoteEntity>>

    @Insert
    suspend fun insertDeadzone(event: SignalDeadzoneEntity): Long

    @Query("SELECT * FROM signal_deadzones ORDER BY timestampUtc DESC LIMIT 50")
    fun observeDeadzones(): Flow<List<SignalDeadzoneEntity>>
}
