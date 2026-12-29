package com.omnimonitor.sentinel

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "atis_events")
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
    val knownCameraUser: Boolean = false,
    val knownMicUser: Boolean = false,
    val maxObservedTxBytes: Long = 0L,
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
}

@Dao
interface AtisBaselineDao {
    @Query("SELECT * FROM app_baselines")
    suspend fun getAllBaselines(): List<AppBaselineEntity>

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
        PermissionChangeEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class SentinelDatabase : RoomDatabase() {
    abstract fun atisEventDao(): AtisEventDao
    abstract fun baselineDao(): AtisBaselineDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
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
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `app_baselines` (`packageName` TEXT NOT NULL, `firstSeenMs` INTEGER NOT NULL, `lastSeenMs` INTEGER NOT NULL, `versionCode` INTEGER NOT NULL, `signerSha256` TEXT, `permFingerprint` TEXT NOT NULL, `knownCameraUser` INTEGER NOT NULL, `knownMicUser` INTEGER NOT NULL, `maxObservedTxBytes` INTEGER NOT NULL, `sampleCount` INTEGER NOT NULL, PRIMARY KEY(`packageName`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `permission_changes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `timestampMs` INTEGER NOT NULL, `packageName` TEXT NOT NULL, `changeType` TEXT NOT NULL, `detail` TEXT NOT NULL)"
                )
            }
        }

        @Volatile
        private var INSTANCE: SentinelDatabase? = null

        fun getInstance(context: Context): SentinelDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SentinelDatabase::class.java,
                    "omnisentinel_atis.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
