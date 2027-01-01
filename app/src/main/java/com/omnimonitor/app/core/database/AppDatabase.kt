package com.omnimonitor.app.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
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
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import com.omnimonitor.app.core.database.entity.MetricRollupEntity
import com.omnimonitor.app.core.database.entity.MonitoringSessionEntity
import com.omnimonitor.app.core.database.entity.NetworkSampleEntity
import com.omnimonitor.app.core.database.entity.NotificationRecordEntity
import com.omnimonitor.app.core.database.entity.ScreenEventEntity
import com.omnimonitor.app.core.database.entity.SignalDeadzoneEntity
import com.omnimonitor.app.core.database.entity.TimelineNoteEntity
import com.omnimonitor.app.core.database.entity.UsageEventEntity
import com.omnimonitor.app.core.database.migrations.DatabaseMigrations
import com.omnimonitor.app.core.resilience.DatabaseBackup
import com.omnimonitor.app.core.resilience.closeOnceOpen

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
        DeviceMeshPeerEntity::class,
        MeshOutboxEntity::class,
        MetricRollupEntity::class
    ],
    version = 7,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun timelineDao(): TimelineDao
    abstract fun sampleDao(): SampleDao
    abstract fun sprint0Dao(): Sprint0Dao
    abstract fun meshDao(): com.omnimonitor.app.core.database.dao.MeshDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        const val DB_NAME = "omnimonitor.db"

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: build(context, DB_NAME).also { INSTANCE = it }
            }
        }

        internal fun build(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(*DatabaseMigrations.ALL)
                .build()

        /** Closes the database and runs [block] before anyone can open it again. The next caller gets a new instance. */
        private fun replaceWhileClosed(block: () -> Unit) = synchronized(this) {
            INSTANCE?.closeOnceOpen()
            INSTANCE = null
            block()
        }

        fun backup(context: Context) = DatabaseBackup(
            context = context,
            databaseName = DB_NAME,
            open = { name -> build(context, name) },
            replaceWhileClosed = ::replaceWhileClosed
        )
    }
}
