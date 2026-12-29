package com.omnimonitor.sentinel

import android.content.Context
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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "atis_events",
    indices = [
        Index(value = ["timestampMs"]),
        Index(value = ["classification"])
    ]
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

@Dao
interface AtisEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: AtisEventEntity): Long

    @Query("SELECT * FROM atis_events ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<AtisEventEntity>>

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

    @Query("SELECT COUNT(*) FROM atis_events WHERE timestampMs >= :sinceMs")
    suspend fun countSince(sinceMs: Long): Int

    @Query("SELECT COUNT(*) FROM atis_events WHERE timestampMs >= :sinceMs AND classification = :classification")
    suspend fun countByClassificationSince(sinceMs: Long, classification: String): Int
}

@Database(
    entities = [AtisEventEntity::class],
    version = 2,
    exportSchema = false
)
abstract class SentinelDatabase : RoomDatabase() {
    abstract fun atisEventDao(): AtisEventDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_atis_events_timestampMs ON atis_events (timestampMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_atis_events_classification ON atis_events (classification)")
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
                ).addMigrations(MIGRATION_1_2).build().also { INSTANCE = it }
            }
        }
    }
}
