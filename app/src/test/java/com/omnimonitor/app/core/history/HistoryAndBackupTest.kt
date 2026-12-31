package com.omnimonitor.app.core.history

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.TimelineNoteEntity
import com.omnimonitor.app.core.history.HistoryKeeper.Companion.DAY_MS
import com.omnimonitor.app.core.history.HistoryKeeper.Companion.HOUR_MS
import com.omnimonitor.app.core.history.HistoryKeeper.Outcome
import com.omnimonitor.app.ui.components.writeDocument
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class HistoryAndBackupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = AppDatabase.getInstance(context)
    private val now = 1_800_000_000_000L

    private val app get() = shadowOf(context as android.app.Application)

    @Before
    fun setUp() = app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    @After
    fun tearDown() {
        db.close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun battery(at: Long, level: Int) = BatterySampleEntity(
        timestampUtc = at, elapsedRealtimeMs = 0, bootId = "b", levelPercent = level, temperatureC = 25f, voltageMv = 4000,
        currentMicroAmps = 0, powerWatts = 0f, isCharging = false, statusLabel = "Discharging"
    )

    private fun event(at: Long) = DeviceEventEntity(
        timestampUtc = at, elapsedRealtimeMs = 0, bootId = "b", eventType = "NOTE", source = "t", summary = "=1+1"
    )

    private fun count(sql: String): Long = db.openHelper.readableDatabase.query("SELECT $sql").use { it.moveToFirst(); it.getLong(0) }

    /** 120 days of two samples an hour: 40% and 60%. */
    private fun fill() = runBlocking {
        val start = (now - 120 * DAY_MS) / HOUR_MS * HOUR_MS
        for (hour in 0 until 120 * 24) {
            db.sampleDao().insertBatterySample(battery(start + hour * HOUR_MS + 1, 40))
            db.sampleDao().insertBatterySample(battery(start + hour * HOUR_MS + 2, 60))
        }
        db.timelineDao().insertDeviceEvents((0L until 120L).map { event(now - it * DAY_MS) })
        db.sprint0Dao().insertTimelineNote(TimelineNoteEntity(timestampUtc = now - 119 * DAY_MS, noteText = "mine"))
    }

    @Test
    fun oldHistoryIsAnnouncedThenCondensed() = runBlocking {
        fill()
        val keeper = HistoryKeeper(context, db)
        assertEquals(Outcome.WAITING_FOR_EXPORT, keeper.runIfDue(now, 14))
        assertEquals(Outcome.WAITING_FOR_EXPORT, keeper.runIfDue(now + 6 * DAY_MS, 14))
        assertEquals(5_760L, count("COUNT(*) FROM battery_samples"))

        val later = now + 7 * DAY_MS
        assertEquals(Outcome.CLEANED, keeper.runIfDue(later, 14))
        assertEquals(Outcome.NOT_DUE, keeper.runIfDue(later + HOUR_MS, 14))
        assertTrue(count("MIN(timestampUtc) FROM battery_samples") >= (later / DAY_MS - 7) * DAY_MS)
        assertTrue(count("MIN(timestampUtc) FROM device_events") >= later - 90 * DAY_MS)
        assertEquals(1L, count("COUNT(*) FROM timeline_notes"))

        // Nothing is lost: kept samples plus the ones behind the figures add up.
        val condensed = count("SUM(samples) FROM metric_rollups WHERE metric = 'battery_percent'")
        assertEquals(5_760L, condensed + count("COUNT(*) FROM battery_samples"))
        assertEquals(50L, count("MIN(avgValue) FROM metric_rollups WHERE metric = 'battery_percent'"))
        assertEquals(50L, count("MAX(avgValue) FROM metric_rollups WHERE metric = 'battery_percent'"))
        assertTrue(count("COUNT(*) FROM metric_rollups WHERE bucketMs = $DAY_MS") > 0)
        assertTrue(count("MIN(bucketStartUtc) FROM metric_rollups WHERE bucketMs = $HOUR_MS") >= later - 91 * DAY_MS)
    }

    @Test
    fun nothingIsDeletedBeforeTheNoticeCouldBeSeen() = runBlocking {
        fill()
        app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val keeper = HistoryKeeper(context, db)
        for (day in 0L..20L step 5) assertEquals(Outcome.WAITING_FOR_EXPORT, keeper.runIfDue(now + day * DAY_MS, 14))
        assertEquals(5_760L, count("COUNT(*) FROM battery_samples"))
        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(Outcome.WAITING_FOR_EXPORT, keeper.runIfDue(now + 21 * DAY_MS, 14))
        assertEquals(Outcome.WAITING_FOR_EXPORT, keeper.runIfDue(now + 27 * DAY_MS, 14))
        assertEquals(Outcome.CLEANED, keeper.runIfDue(now + 28 * DAY_MS, 14))
    }

    @Test
    fun aNewInstallNeedsNoAnnouncement() = runBlocking {
        db.sampleDao().insertBatterySample(battery(now, 50))
        assertEquals(Outcome.CLEANED, HistoryKeeper(context, db).runIfDue(now, 14))
        assertEquals(1L, count("COUNT(*) FROM battery_samples"))
    }

    @Test
    fun olderPagesContinueWithoutGapsOrRepeats() = runBlocking {
        db.timelineDao().insertDeviceEvents(List(25) { event(now - it / 5) })
        val seen = mutableListOf<Long>()
        var last = db.timelineDao().queryBetween(0, now, 10)
        while (last.isNotEmpty()) {
            seen += last.map { it.id }
            last = db.timelineDao().queryOlder(0, last.last().timestampUtc, last.last().id, 10)
        }
        assertEquals(25, seen.toSet().size)
        assertEquals(25, seen.size)
    }

    @Test
    fun exportHoldsEveryTableAndNoFormulas() = runBlocking {
        db.timelineDao().insertDeviceEvent(event(now))
        val out = ByteArrayOutputStream()
        HistoryExporter.writeZip(db, out)
        val files = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes().decodeToString() }
        }
        assertEquals(HistoryKeeper.EXPORTED_TABLES.map { "$it.csv" }.toSet(), files.keys)
        assertTrue(files.getValue("device_events.csv").contains("\"'=1+1\""))
    }

    @Test
    fun aBackupSavedToAChosenFileCanBeRestored() = runBlocking {
        db.sprint0Dao().insertTimelineNote(TimelineNoteEntity(timestampUtc = now, noteText = "before"))
        val file = File(context.cacheDir, "chosen.ombk")
        val passphrase = "correct horse".toCharArray()
        assertEquals("Saved.", writeDocument(context, Uri.fromFile(file)) { AppDatabase.backup(context).export(it, passphrase) })
        db.sprint0Dao().insertTimelineNote(TimelineNoteEntity(timestampUtc = now, noteText = "after"))
        assertEquals(2L, count("COUNT(*) FROM timeline_notes"))
        file.inputStream().use { AppDatabase.backup(context).restore(it, passphrase) }
        assertEquals(1L, count("COUNT(*) FROM timeline_notes"))
    }

    @Test
    fun aFailedExportSaysSo() = runBlocking {
        val message = writeDocument(context, Uri.fromFile(File(context.cacheDir, "x"))) { error("disk full") }
        assertEquals("Not saved: disk full", message)
        assertTrue(writeDocument(context, Uri.fromFile(File(context.cacheDir, "x")), null).startsWith("Not saved"))
    }

    @Test
    fun version6IsUpgradedWithItsHistory() {
        val schema = JSONObject(File("schemas/com.omnimonitor.app.core.database.AppDatabase/6.json").readText()).getJSONObject("database")
        val file = context.getDatabasePath(AppDatabase.DB_NAME).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (k in 0 until indices.length()) old.execSQL(indices.getJSONObject(k).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            old.execSQL("INSERT INTO network_samples VALUES (1, $now, 0, 'b', 5, 6, 0, 0, NULL, 'Wi-Fi')")
            old.execSQL("INSERT INTO network_samples VALUES (2, $now, 0, 'b', 5, 6, 70, 0, NULL, 'Wi-Fi')")
            old.version = 6
        }
        val rows = runBlocking { db.sampleDao().networkBetween(0, Long.MAX_VALUE) } // Room checks the whole schema here.
        assertNull(rows[0].wifiBytes24h)
        assertEquals(70L, rows[1].wifiBytes24h)
        assertEquals(0L, rows[1].mobileBytes24h)
        val tables = db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type = 'table'").use {
            generateSequence { if (it.moveToNext()) it.getString(0) else null }.toList()
        }
        assertFalse(tables.any { it.startsWith("lock_") || it.startsWith("totp_") || it.startsWith("pip_") })
    }
}
