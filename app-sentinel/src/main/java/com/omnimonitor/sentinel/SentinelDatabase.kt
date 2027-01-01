package com.omnimonitor.sentinel

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.omnimonitor.app.core.resilience.DatabaseBackup
import com.omnimonitor.app.core.resilience.closeOnceOpen
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "atis_events",
    indices = [Index("timestampMs"), Index("classification")]
)
data class AtisEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long,
    val eventType: String,
    val packageName: String?,
    val classification: String,
    val evidenceSource: String,
    val detail: String,
    val limitations: String
)

@Entity(tableName = "app_baselines")
data class AppBaselineEntity(
    @PrimaryKey val packageName: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val versionCode: Long,
    val signerSha256: String?,
    val permFingerprint: String,
    val sampleCount: Int = 1
)

@Entity(tableName = "permission_changes")
data class PermissionChangeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long,
    val packageName: String,
    val changeType: String, // "NEW_APP", "PERM_ESCALATION", "SIGNER_CHANGED", "VERSION_UPDATED"
    val detail: String
)

/** How one app normally uses one sensor. */
@Entity(tableName = "sensor_use", primaryKeys = ["packageName", "sensorType"])
data class SensorUseEntity(
    val packageName: String,
    val sensorType: String,
    val uses: Int,
    val onScreenUses: Int,
    val firstUsedMs: Long,
    val lastUsedMs: Long,
    /** 24 counts, one for each hour of the day. */
    val hourCounts: String,
    val timedUses: Int = 0,
    val totalDurationMs: Long = 0L,
    val maxSentBytes: Long = 0L
)

/** One problem, however often it is seen again. */
@Entity(
    tableName = "findings",
    indices = [Index(value = ["category", "subject", "fingerprint"], unique = true), Index("status")]
)
data class FindingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val category: String,
    val subject: String,
    val fingerprint: String,
    val severity: String,
    val title: String,
    val detail: String,
    val evidence: String,
    val signerSha256: String?,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val occurrences: Int,
    val status: String,
    val lastAlertMs: Long?,
    val expectedUntilMs: Long?,
    /** An alert that the user has not been shown yet. */
    @ColumnInfo(defaultValue = "0") val alertDue: Boolean = false
)

@Dao
interface FindingDao {
    @Query("SELECT * FROM findings WHERE category = :category AND subject = :subject AND fingerprint = :fingerprint")
    suspend fun find(category: String, subject: String, fingerprint: String): FindingEntity?

    @Query("SELECT * FROM findings WHERE id = :id")
    suspend fun byId(id: Long): FindingEntity?

    @Insert
    suspend fun insert(finding: FindingEntity): Long

    @Update
    suspend fun update(finding: FindingEntity)

    @Query("UPDATE findings SET lastAlertMs = :nowMs, alertDue = 0 WHERE id IN (:ids)")
    suspend fun markAlerted(ids: List<Long>, nowMs: Long)

    @Query("SELECT * FROM findings WHERE status IN ('OPEN', 'ACKNOWLEDGED') AND category IN (:categories)")
    suspend fun active(categories: List<String>): List<FindingEntity>

    @Query("SELECT * FROM findings WHERE status != 'RESOLVED' ORDER BY status = 'OPEN' DESC, lastSeenMs DESC")
    fun observeUnresolved(): Flow<List<FindingEntity>>

    @Query("SELECT * FROM findings WHERE alertDue = 1 ORDER BY id")
    suspend fun alertsDue(): List<FindingEntity>

    @Query("SELECT * FROM findings ORDER BY id")
    suspend fun all(): List<FindingEntity>

    @Query("DELETE FROM findings WHERE status = 'RESOLVED' AND lastSeenMs < :cutoffMs")
    suspend fun pruneResolved(cutoffMs: Long)
}

@Dao
interface SensorUseDao {
    @Query("SELECT * FROM sensor_use WHERE packageName = :pkg AND sensorType = :sensorType")
    suspend fun get(pkg: String, sensorType: String): SensorUseEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(use: SensorUseEntity)
}

@Dao
interface AtisEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: AtisEventEntity): Long

    @Query("SELECT * FROM atis_events ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<AtisEventEntity>>

    @Query("SELECT * FROM atis_events ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 200): List<AtisEventEntity>

    @Query(
        "SELECT * FROM atis_events WHERE " +
            "detail LIKE '%' || :query || '%' OR " +
            "IFNULL(packageName, '') LIKE '%' || :query || '%' OR " +
            "eventType LIKE '%' || :query || '%' OR " +
            "classification LIKE '%' || :query || '%' " +
            "ORDER BY timestampMs DESC LIMIT 200"
    )
    suspend fun search(query: String): List<AtisEventEntity>

    @Query("DELETE FROM atis_events WHERE timestampMs < :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long)

    @Query("DELETE FROM atis_events")
    suspend fun clearAll()
}

@Dao
interface AtisBaselineDao {
    @Query("SELECT * FROM app_baselines")
    suspend fun getAllBaselines(): List<AppBaselineEntity>

    @Query("SELECT MIN(firstSeenMs) FROM app_baselines")
    suspend fun firstSeenMs(): Long?

    @Query("SELECT * FROM app_baselines WHERE packageName = :pkg LIMIT 1")
    suspend fun getBaseline(pkg: String): AppBaselineEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBaseline(baseline: AppBaselineEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChange(change: PermissionChangeEntity): Long

    @Query("SELECT * FROM permission_changes ORDER BY timestampMs DESC LIMIT :limit")
    fun observeChanges(limit: Int = 100): Flow<List<PermissionChangeEntity>>

    @Query("SELECT * FROM permission_changes ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecentChanges(limit: Int = 100): List<PermissionChangeEntity>
}

@Database(
    entities = [
        AtisEventEntity::class,
        AppBaselineEntity::class,
        PermissionChangeEntity::class,
        SensorUseEntity::class,
        FindingEntity::class
    ],
    version = 5,
    exportSchema = true
)
abstract class SentinelDatabase : RoomDatabase() {
    abstract fun atisEventDao(): AtisEventDao
    abstract fun baselineDao(): AtisBaselineDao
    abstract fun sensorUseDao(): SensorUseDao
    abstract fun findingDao(): FindingDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_atis_events_timestampMs` ON `atis_events` (`timestampMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_atis_events_classification` ON `atis_events` (`classification`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `app_baselines` (`packageName` TEXT NOT NULL, `firstSeenMs` INTEGER NOT NULL, `lastSeenMs` INTEGER NOT NULL, `versionCode` INTEGER NOT NULL, `signerSha256` TEXT, `permFingerprint` TEXT NOT NULL, `knownCameraUser` INTEGER NOT NULL, `knownMicUser` INTEGER NOT NULL, `maxObservedTxBytes` INTEGER NOT NULL, `sampleCount` INTEGER NOT NULL, PRIMARY KEY(`packageName`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `permission_changes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `timestampMs` INTEGER NOT NULL, `packageName` TEXT NOT NULL, `changeType` TEXT NOT NULL, `detail` TEXT NOT NULL)"
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_1_2.migrate(db)
            }
        }

        /** Holding a permission is not the same as using it, so the old "known user" columns go. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE `app_baselines_new` (`packageName` TEXT NOT NULL, `firstSeenMs` INTEGER NOT NULL, `lastSeenMs` INTEGER NOT NULL, `versionCode` INTEGER NOT NULL, `signerSha256` TEXT, `permFingerprint` TEXT NOT NULL, `sampleCount` INTEGER NOT NULL, PRIMARY KEY(`packageName`))"
                )
                db.execSQL(
                    "INSERT INTO `app_baselines_new` SELECT `packageName`, `firstSeenMs`, `lastSeenMs`, `versionCode`, `signerSha256`, `permFingerprint`, `sampleCount` FROM `app_baselines`"
                )
                db.execSQL("DROP TABLE `app_baselines`")
                db.execSQL("ALTER TABLE `app_baselines_new` RENAME TO `app_baselines`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sensor_use` (`packageName` TEXT NOT NULL, `sensorType` TEXT NOT NULL, `uses` INTEGER NOT NULL, `onScreenUses` INTEGER NOT NULL, `firstUsedMs` INTEGER NOT NULL, `lastUsedMs` INTEGER NOT NULL, `hourCounts` TEXT NOT NULL, `timedUses` INTEGER NOT NULL, `totalDurationMs` INTEGER NOT NULL, `maxSentBytes` INTEGER NOT NULL, PRIMARY KEY(`packageName`, `sensorType`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `findings` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `category` TEXT NOT NULL, `subject` TEXT NOT NULL, `fingerprint` TEXT NOT NULL, `severity` TEXT NOT NULL, `title` TEXT NOT NULL, `detail` TEXT NOT NULL, `evidence` TEXT NOT NULL, `signerSha256` TEXT, `firstSeenMs` INTEGER NOT NULL, `lastSeenMs` INTEGER NOT NULL, `occurrences` INTEGER NOT NULL, `status` TEXT NOT NULL, `lastAlertMs` INTEGER, `expectedUntilMs` INTEGER)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_findings_category_subject_fingerprint` ON `findings` (`category`, `subject`, `fingerprint`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_findings_status` ON `findings` (`status`)")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `findings` ADD COLUMN `alertDue` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `findings` SET `alertDue` = 1 WHERE `status` = 'OPEN' AND `severity` = 'CRITICAL' AND `lastAlertMs` IS NULL")
            }
        }

        const val DB_NAME = "omnisentinel_atis.db"

        @Volatile
        private var INSTANCE: SentinelDatabase? = null

        fun getInstance(context: Context): SentinelDatabase =
            INSTANCE ?: synchronized(this) { INSTANCE ?: build(context, DB_NAME).also { INSTANCE = it } }

        internal fun build(context: Context, name: String): SentinelDatabase =
            Room.databaseBuilder(context.applicationContext, SentinelDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()

        /** Closes the database and runs [block] before anyone can open it again. The next caller gets a new instance. */
        internal fun replaceWhileClosed(block: () -> Unit) = synchronized(this) {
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
