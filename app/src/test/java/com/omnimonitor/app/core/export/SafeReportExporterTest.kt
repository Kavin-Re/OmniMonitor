package com.omnimonitor.app.core.export

import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeReportExporterTest {
    @Test
    fun `TelemetryExporter and SafeReportExporter neutralize leading-space CSV formulas and HTML XSS`() {
        val cell = TelemetryExporter.neutralizeCsvCell("  =CMD|' /C calc'!A0")
        assertTrue(cell.startsWith("\"'"))

        val ev = DeviceEventEntity(
            id = 1L,
            timestampUtc = 1000L,
            elapsedRealtimeMs = 100L,
            bootId = "b1",
            endTimestampUtc = null,
            durationMs = null,
            eventType = "TEST|TYPE",
            source = "SRC\nINJECT",
            sourceEventKey = "k1",
            confidence = 1.0f,
            summary = "<script>alert(1)</script>"
        )
        val html = SafeReportExporter.exportSafeHtml("Title<script>", listOf(ev))
        assertFalse(html.contains("<script>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))

        val md = SafeReportExporter.exportMarkdown("T\nH", listOf(ev))
        assertTrue(md.contains("# T H"))
        assertTrue(md.contains("TEST\\|TYPE"))
        assertTrue(md.contains("SRC INJECT"))
    }
}
