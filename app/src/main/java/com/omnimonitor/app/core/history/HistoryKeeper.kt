package com.omnimonitor.app.core.history

import android.content.Context
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.notifications.PostResult

/**
 * Keeps the history from growing for ever. Detailed samples stay 7 days, then only hourly figures remain for
 * 90 days, and daily figures after that. Events and notifications stay as long as the user chose.
 */
class HistoryKeeper(private val context: Context, private val db: AppDatabase) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    enum class Outcome { NOT_DUE, WAITING_FOR_EXPORT, CLEANED }

    suspend fun runIfDue(nowUtc: Long, notificationDays: Int): Outcome {
        if (nowUtc - prefs.getLong(LAST_RUN, 0L) in 0 until DAY_MS) return Outcome.NOT_DUE
        // An update must not silently delete what earlier versions kept for ever.
        if (!prefs.getBoolean(FIRST_CLEANUP_DONE, false)) {
            val announced = prefs.getLong(ANNOUNCED, 0L)
            if (announced == 0L && hasOldRows(nowUtc)) {
                // The 7 days start when the notice was seen, so nothing is deleted without one. Until then, try daily.
                val edit = prefs.edit().putLong(LAST_RUN, nowUtc)
                if (announce()) edit.putLong(ANNOUNCED, nowUtc)
                edit.apply()
                return Outcome.WAITING_FOR_EXPORT
            }
            if (announced != 0L && nowUtc - announced < GRACE_MS) return Outcome.WAITING_FOR_EXPORT
        }
        clean(nowUtc, notificationDays)
        prefs.edit().putBoolean(FIRST_CLEANUP_DONE, true).putLong(LAST_RUN, nowUtc).apply()
        return Outcome.CLEANED
    }

    private fun announce(): Boolean {
        val result = OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P2_HEADS_UP,
            dedupKey = "history_cleanup",
            title = "Old history will be condensed in 7 days",
            body = "Detailed samples older than a week become hourly figures, and events older than " +
                "${eventDays(context)} days are removed. To keep everything, export it in Settings first.",
            targetRoute = "settings"
        )
        return result != PostResult.BLOCKED
    }

    private suspend fun hasOldRows(nowUtc: Long): Boolean = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        SAMPLES.keys.any { (oldest(sql, it, "timestampUtc") ?: nowUtc) < nowUtc - RAW_DAYS * DAY_MS } ||
            (oldest(sql, "device_events", "timestampUtc") ?: nowUtc) < nowUtc - eventDays(context) * DAY_MS
    }

    private suspend fun clean(nowUtc: Long, notificationDays: Int) {
        SAMPLES.forEach { (table, metrics) -> condense(table, metrics, nowUtc - RAW_DAYS * DAY_MS) }
        condenseHourlyToDaily(nowUtc - HOURLY_DAYS * DAY_MS)
        val eventCutoff = nowUtc - eventDays(context) * DAY_MS
        EVENTS.forEach { (table, time) -> deleteInBatches(table, time, eventCutoff) }
        DIAGNOSTICS.forEach { (table, time) -> deleteInBatches(table, time, nowUtc - DIAGNOSTIC_DAYS * DAY_MS) }
        deleteInBatches("notification_records", "timestampUtc", nowUtc - notificationDays * DAY_MS)
    }

    /** One day per transaction, so that a stop half way neither loses nor counts anything twice. */
    private suspend fun condense(table: String, metrics: Map<String, String>, cutoffUtc: Long) {
        val end = cutoffUtc / DAY_MS * DAY_MS
        while (true) {
            val more = db.withTransaction {
                val sql = db.openHelper.writableDatabase
                val first = oldest(sql, table, "timestampUtc") ?: return@withTransaction false
                if (first >= end) return@withTransaction false
                val dayEnd = (first / DAY_MS + 1) * DAY_MS
                metrics.forEach { (metric, column) ->
                    sql.execSQL(
                        "INSERT OR REPLACE INTO metric_rollups (metric, bucketMs, bucketStartUtc, samples, minValue, maxValue, avgValue) " +
                            "SELECT '$metric', $HOUR_MS, timestampUtc / $HOUR_MS * $HOUR_MS AS bucket, COUNT($column), MIN($column), " +
                            "MAX($column), AVG($column) FROM $table WHERE timestampUtc < ? AND $column IS NOT NULL GROUP BY bucket",
                        arrayOf(dayEnd)
                    )
                }
                sql.execSQL("DELETE FROM $table WHERE timestampUtc < ?", arrayOf(dayEnd))
                true
            }
            if (!more) return
        }
    }

    private suspend fun condenseHourlyToDaily(cutoffUtc: Long) = db.withTransaction {
        val end = cutoffUtc / DAY_MS * DAY_MS
        val sql = db.openHelper.writableDatabase
        sql.execSQL(
            "INSERT OR REPLACE INTO metric_rollups (metric, bucketMs, bucketStartUtc, samples, minValue, maxValue, avgValue) " +
                "SELECT metric, $DAY_MS, bucketStartUtc / $DAY_MS * $DAY_MS AS bucket, SUM(samples), MIN(minValue), MAX(maxValue), " +
                "SUM(avgValue * samples) / SUM(samples) FROM metric_rollups WHERE bucketMs = $HOUR_MS AND bucketStartUtc < ? " +
                "GROUP BY metric, bucket",
            arrayOf(end)
        )
        sql.execSQL("DELETE FROM metric_rollups WHERE bucketMs = $HOUR_MS AND bucketStartUtc < ?", arrayOf(end))
    }

    private suspend fun deleteInBatches(table: String, timeColumn: String, cutoffUtc: Long) {
        while (true) {
            val deleted = db.withTransaction {
                db.openHelper.writableDatabase.compileStatement(
                    "DELETE FROM $table WHERE rowid IN (SELECT rowid FROM $table WHERE $timeColumn < $cutoffUtc LIMIT $BATCH)"
                ).use { it.executeUpdateDelete() }
            }
            if (deleted < BATCH) return
        }
    }

    private fun oldest(sql: SupportSQLiteDatabase, table: String, timeColumn: String): Long? =
        sql.query("SELECT MIN($timeColumn) FROM $table").use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    companion object {
        const val DAY_MS = 86_400_000L
        const val HOUR_MS = 3_600_000L
        const val RAW_DAYS = 7
        const val HOURLY_DAYS = 90
        private const val DIAGNOSTIC_DAYS = 30
        private const val GRACE_MS = 7 * DAY_MS
        private const val BATCH = 5_000
        private const val PREFS = "omni_history"
        private const val LAST_RUN = "last_run"
        private const val ANNOUNCED = "announced"
        private const val FIRST_CLEANUP_DONE = "first_cleanup_done"
        private const val EVENT_DAYS = "event_days"
        val EVENT_DAY_CHOICES = listOf(30, 90, 180, 365)

        /** Table to its figures: rollup name to column. */
        private val SAMPLES = mapOf(
            "battery_samples" to mapOf(
                "battery_percent" to "levelPercent", "battery_temperature_c" to "temperatureC", "battery_power_w" to "powerWatts"
            ),
            "network_samples" to mapOf(
                "download_bytes_per_s" to "rxBytesPerSec", "upload_bytes_per_s" to "txBytesPerSec", "mobile_bytes_24h" to "mobileBytes24h"
            )
        )
        private val EVENTS = mapOf(
            "device_events" to "timestampUtc", "usage_events" to "timestampUtc", "screen_events" to "timestampUtc",
            "signal_deadzones" to "timestampUtc", "hotspot_sessions" to "startTimestampUtc",
            "charge_sessions" to "startTimestampUtc", "monitoring_sessions" to "startTimestampUtc", "boot_sessions" to "firstSeenUtc"
        )
        private val DIAGNOSTICS = mapOf("coverage_ledger" to "timestampUtc", "capability_snapshots" to "timestampUtc")

        /** Everything worth exporting. */
        val EXPORTED_TABLES = SAMPLES.keys + EVENTS.keys + listOf("notification_records", "timeline_notes", "metric_rollups")

        fun eventDays(context: Context): Int = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(EVENT_DAYS, 90)

        fun setEventDays(context: Context, days: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(EVENT_DAYS, days.coerceIn(7, 3_650)).apply()
        }

        fun databaseBytes(context: Context): Long = listOf("", "-wal", "-shm").sumOf {
            java.io.File(context.getDatabasePath(AppDatabase.DB_NAME).path + it).length()
        }
    }
}
