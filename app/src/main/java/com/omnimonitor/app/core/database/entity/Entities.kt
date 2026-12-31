package com.omnimonitor.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "device_events",
    indices = [
        Index(value = ["source", "sourceEventKey"], unique = true),
        Index(value = ["timestampUtc"])
    ]
)
data class DeviceEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val endTimestampUtc: Long? = null,
    val durationMs: Long? = null,
    val eventType: String,
    val source: String,
    val sourceEventKey: String? = null,
    val confidence: Float? = null,
    val summary: String,
    val metadataJson: String? = null
)

@Entity(
    tableName = "battery_samples",
    indices = [Index(value = ["timestampUtc"])]
)
data class BatterySampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val levelPercent: Int,
    val temperatureC: Float,
    val voltageMv: Int,
    val currentMicroAmps: Int,
    val powerWatts: Float,
    val isCharging: Boolean,
    val statusLabel: String
)

@Entity(
    tableName = "network_samples",
    indices = [Index(value = ["timestampUtc"])]
)
data class NetworkSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
    /** Null when it was not measured, for example without usage access. */
    val wifiBytes24h: Long?,
    val mobileBytes24h: Long?,
    val tetheringBytes24h: Long?,
    val activeTransport: String
)

@Entity(
    tableName = "usage_events",
    indices = [
        Index(value = ["dedupKey"], unique = true),
        Index(value = ["timestampUtc"])
    ]
)
data class UsageEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dedupKey: String,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val packageName: String,
    val appName: String,
    val eventCode: Int,
    val eventLabel: String
)

@Entity(
    tableName = "screen_events",
    indices = [
        Index(value = ["dedupKey"], unique = true),
        Index(value = ["timestampUtc"])
    ]
)
data class ScreenEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dedupKey: String,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val eventType: String
)

@Entity(
    tableName = "hotspot_sessions",
    indices = [Index(value = ["startTimestampUtc"])]
)
data class HotspotSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTimestampUtc: Long,
    val endTimestampUtc: Long? = null,
    val startElapsedMs: Long,
    val bootId: String,
    val detectionSource: String,
    val confidence: Float,
    val tetheringBytesDelta: Long? = null,
    val stateLabel: String
) {
    companion object {
        /** Older versions wrote STOPPED, with the traffic of the last 24 hours instead of the session's. */
        const val ENDED = "ENDED"
    }
}

@Entity(
    tableName = "notification_records",
    indices = [
        Index(value = ["dedupKey"], unique = true),
        Index(value = ["timestampUtc"])
    ]
)
data class NotificationRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dedupKey: String,
    val timestampUtc: Long,
    val packageName: String,
    val category: String?,
    val titleOptIn: String?
)

@Entity(
    tableName = "coverage_ledger",
    indices = [Index(value = ["timestampUtc"])]
)
data class CoverageLedgerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val bootId: String,
    val collectorName: String,
    val status: String,
    val detail: String
)

@Entity(
    tableName = "boot_sessions",
    indices = [Index(value = ["bootId"], unique = true)]
)
data class BootSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bootId: String,
    val bootCount: Int,
    val firstSeenUtc: Long,
    val bootTimeApproxUtc: Long
)

@Entity(
    tableName = "capability_snapshots",
    indices = [Index(value = ["timestampUtc"])]
)
data class CapabilitySnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val capabilityName: String,
    val state: String,
    val detail: String
)

@Entity(
    tableName = "monitoring_sessions",
    indices = [Index(value = ["startTimestampUtc"])]
)
data class MonitoringSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionType: String,
    val startTimestampUtc: Long,
    val endTimestampUtc: Long? = null,
    val bootId: String,
    val status: String
)

@Entity(
    tableName = "intelligence_insights",
    indices = [Index(value = ["ruleId"], unique = true)]
)
data class IntelligenceInsightEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ruleId: String,
    val title: String,
    val severity: String,
    val detail: String,
    val timestampUtc: Long,
    val bootId: String
)

@Entity(
    tableName = "collector_coverage",
    indices = [Index(value = ["collectorName"], unique = true)]
)
data class CollectorCoverageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val collectorName: String,
    val lastRunUtc: Long,
    val lastSuccessUtc: Long?,
    val failureCount: Int,
    val status: String,
    val lastError: String? = null
)

@Entity(
    tableName = "charge_sessions",
    indices = [Index(value = ["startTimestampUtc"])]
)
data class ChargeSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTimestampUtc: Long,
    val endTimestampUtc: Long? = null,
    val startPercent: Int,
    val endPercent: Int? = null,
    val avgPowerWatts: Float = 0f,
    val chargerQuality: String = "Unknown",
    val bootId: String
)

@Entity(
    tableName = "timeline_notes",
    indices = [Index(value = ["timestampUtc"])]
)
data class TimelineNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val noteText: String,
    val tag: String = "USER_NOTE"
)

@Entity(
    tableName = "signal_deadzones",
    indices = [Index(value = ["timestampUtc"])]
)
data class SignalDeadzoneEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val transport: String,
    val rssiDbm: Int,
    val detail: String,
    val bootId: String
)

/** Figures for one hour or one day, kept after the samples behind them are deleted. */
@Entity(tableName = "metric_rollups", primaryKeys = ["metric", "bucketMs", "bucketStartUtc"])
data class MetricRollupEntity(
    val metric: String,
    val bucketMs: Long,
    val bucketStartUtc: Long,
    val samples: Int,
    val minValue: Double,
    val maxValue: Double,
    val avgValue: Double
)
