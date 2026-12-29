package com.omnimonitor.app.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.dao.MeshDao
import com.omnimonitor.app.core.database.dao.SampleDao
import com.omnimonitor.app.core.database.dao.Sprint0Dao
import com.omnimonitor.app.core.database.dao.TimelineDao
import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CapabilitySnapshotEntity
import com.omnimonitor.app.core.database.entity.ChargeSessionEntity
import com.omnimonitor.app.core.database.entity.CollectorCoverageEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.database.entity.IntelligenceInsightEntity
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import com.omnimonitor.app.core.database.entity.MonitoringSessionEntity
import com.omnimonitor.app.core.database.entity.NetworkSampleEntity
import com.omnimonitor.app.core.database.entity.NotificationRecordEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.ScreenEventEntity
import com.omnimonitor.app.core.database.entity.SignalDeadzoneEntity
import com.omnimonitor.app.core.database.entity.TimelineNoteEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.database.entity.TotpRecoveryCodeEntity
import com.omnimonitor.app.core.database.entity.UsageEventEntity
import com.omnimonitor.app.core.database.migrations.DatabaseMigrations

@Database(
    entities = [
        DeviceEventEntity::class,
        BatterySampleEntity::class,
        NetworkSampleEntity::class,
        UsageEventEntity::class,
        ScreenEventEntity::class,
        HotspotSessionEntity::class,
        NotificationRecordEntity::class,
        CoverageLedgerEntity::class,
        BootSessionEntity::class,
        CapabilitySnapshotEntity::class,
        MonitoringSessionEntity::class,
        IntelligenceInsightEntity::class,
        CollectorCoverageEntity::class,
        ChargeSessionEntity::class,
        TimelineNoteEntity::class,
        SignalDeadzoneEntity::class,
        LockRuleEntity::class,
        LockRuleMemberEntity::class,
        LockPoolUsageEntity::class,
        LockUsageJournalEntity::class,
        LockEventEntity::class,
        LockTimerEntity::class,
        LockSuspensionEntity::class,
        PipAppOpJournalEntity::class,
        TotpConfigEntity::class,
        TotpRecoveryCodeEntity::class,
        DeviceMeshPeerEntity::class,
        MeshOutboxEntity::class
    ],
    version = 6,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun timelineDao(): TimelineDao
    abstract fun sampleDao(): SampleDao
    abstract fun sprint0Dao(): Sprint0Dao
    abstract fun lockDao(): LockDao
    abstract fun meshDao(): com.omnimonitor.app.core.database.dao.MeshDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "omnimonitor.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(*DatabaseMigrations.ALL)
                    .build()
                    .also { INSTANCE = it }
            }
        }

        fun closeAndClearInstance() {
            synchronized(this) {
                runCatching { INSTANCE?.close() }
                INSTANCE = null
            }
        }
    }
}
