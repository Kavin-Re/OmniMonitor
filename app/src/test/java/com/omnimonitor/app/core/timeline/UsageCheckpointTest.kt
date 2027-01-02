package com.omnimonitor.app.core.timeline

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UsageCheckpointTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val db get() = AppDatabase.getInstance(context)
    private val prefs = DataPlanPreferences(context)
    private val hour = 3_600_000L

    @Before
    fun allow() = shadowOf(context.getSystemService(AppOpsManager::class.java))
        .setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, AppOpsManager.MODE_ALLOWED)

    @After
    fun tearDown() {
        db.close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun opened(pkg: String, at: Long) = shadowOf(context.getSystemService(UsageStatsManager::class.java)).addEvent(
        ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass("Main").setTimeStamp(at).setEventType(Event.ACTIVITY_RESUMED).build()
    )

    private suspend fun ingest() = TimelineRepository(context, db, prefs).ingestUsageEventsSinceCheckpoint()
    private suspend fun kept() = db.sampleDao().usageBetween(0, Long.MAX_VALUE).map { it.packageName }

    /** As if the last run had been [agoMs] ago, when the clock was [aheadMs] ahead of the one now. */
    private suspend fun lastRun(agoMs: Long, aheadMs: Long) = prefs.setUsageCheckpoint(
        TimeUtils.nowUtcMs() - agoMs + aheadMs, (TimeUtils.elapsedMs() - agoMs).coerceAtLeast(1L), TimeUtils.bootId()
    )

    @Test
    fun whenTheClockWasAhead_nothingIsLost() = runBlocking {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofHours(5))
        val now = TimeUtils.nowUtcMs()
        lastRun(agoMs = hour, aheadMs = hour)
        opened("new.app", now - hour / 6)
        ingest()
        ingest()
        assertEquals(listOf("new.app"), kept())
    }

    @Test
    fun anEventThatAndroidMovedWithTheClock_isStoredOnce() = runBlocking {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofHours(5))
        val now = TimeUtils.nowUtcMs()
        opened("app", now - 3_000)
        ingest()
        assertEquals(listOf("app"), kept())
        // The clock goes back by 10 minutes. Android moves the event, and so does the copy here.
        lastRun(agoMs = TimeUtils.nowUtcMs() - now, aheadMs = 600_000)
        db.openHelper.writableDatabase.execSQL("UPDATE usage_events SET timestampUtc = timestampUtc + 600000, dedupKey = 'old'")
        opened("new.app", now - 1_000)
        ingest()
        assertEquals(listOf("app", "new.app"), kept().sorted())
    }

    @Test
    fun theCheckpointMovesWithTheClock_andIsNeverInTheFuture() {
        fun of(savedUtc: Long, savedElapsed: Long, savedBoot: String?, now: Long, elapsed: Long) =
            UsageCheckpoint.of(DataPlanSettings(usageIngestionCheckpointUtc = savedUtc, usageCheckpointElapsedMs = savedElapsed, usageCheckpointBootId = savedBoot), now, elapsed, "a")
        val day = 24 * hour
        val t = 1_000 * day
        assertEquals(UsageCheckpoint(t - 5_000), of(t, hour, "a", t + hour, 2 * hour))
        assertEquals("one hour forward", UsageCheckpoint(t + hour - 5_000, hour), of(t, hour, "a", t + 2 * hour, 2 * hour))
        assertEquals("three hours back", UsageCheckpoint(t - 3 * hour - 5_000, -3 * hour), of(t, hour, "a", t - 2 * hour, 2 * hour))
        assertEquals("small corrections are none", UsageCheckpoint(t - 5_000), of(t, hour, "a", t + hour + 1_500, 2 * hour))
        assertEquals("ahead before a restart", UsageCheckpoint(t - hour - 5_000), of(t + day, 9 * hour, "b", t, hour))
        assertEquals("saved by an older version", UsageCheckpoint(t - hour - 5_000), of(t + day, 0, null, t, hour))
        assertEquals(UsageCheckpoint(t - day), of(0, 0, null, t, hour))
        assertEquals(UsageCheckpoint(t - 3 * day), of(t - 9 * day, 1, "b", t, hour))
    }
}
