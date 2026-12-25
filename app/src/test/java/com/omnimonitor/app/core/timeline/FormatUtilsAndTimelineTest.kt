package com.omnimonitor.app.core.timeline

import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatUtilsAndTimelineTest {
    @Test
    fun formatBytes_handlesZeroNegativeAndUnits() {
        assertEquals("0 B", FormatUtils.formatBytes(0L))
        assertEquals("0 B", FormatUtils.formatBytes(-42L))
        assertEquals("512.0 B", FormatUtils.formatBytes(512L))
        assertEquals("1.0 KB", FormatUtils.formatBytes(1024L))
        assertEquals("2.0 MB", FormatUtils.formatBytes(2L * 1024L * 1024L))
    }

    @Test
    fun formatDuration_clampsNegativeAndFormatsRanges() {
        assertEquals("0s", FormatUtils.formatDuration(-5000L))
        assertEquals("45s", FormatUtils.formatDuration(45_000L))
        assertEquals("2m 5s", FormatUtils.formatDuration(125_000L))
        assertEquals("1h 1m", FormatUtils.formatDuration(3_665_000L))
    }

    @Test
    fun timelineComparisonEngine_summarizesAndFindsLatestByTimestamp() {
        val events = listOf(
            DeviceEventEntity(
                timestampUtc = 1000L,
                elapsedRealtimeMs = 1000L,
                bootId = "boot1",
                eventType = "HOTSPOT_ON",
                source = "net",
                summary = "Older hotspot event"
            ),
            DeviceEventEntity(
                timestampUtc = 5000L,
                elapsedRealtimeMs = 5000L,
                bootId = "boot1",
                eventType = "HOTSPOT_OFF",
                source = "net",
                summary = "Newest hotspot event"
            ),
            DeviceEventEntity(
                timestampUtc = 3000L,
                elapsedRealtimeMs = 3000L,
                bootId = "boot1",
                eventType = "BATTERY_LOW",
                source = "power",
                summary = "15% left"
            )
        )

        val summary = TimelineComparisonEngine.summarize("Today", events)
        assertEquals(3, summary.totalEvents)
        assertEquals(2, summary.hotspotEvents)
        assertEquals(1, summary.batteryEvents)

        val answer = TimelineComparisonEngine.askTimeline("hotspot", events)
        assertTrue(answer.contains("Newest hotspot event"))
    }
}
