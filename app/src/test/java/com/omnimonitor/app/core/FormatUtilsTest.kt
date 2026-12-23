package com.omnimonitor.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatUtilsTest {
    @Test
    fun formatBytes_handlesZeroAndUnits() {
        assertEquals("0 B", FormatUtils.formatBytes(0L))
        assertEquals("1.0 KB", FormatUtils.formatBytes(1024L))
        assertEquals("1.0 MB", FormatUtils.formatBytes(1024L * 1024L))
        assertEquals("1.0 GB", FormatUtils.formatBytes(1024L * 1024L * 1024L))
    }

    @Test
    fun formatBytesPerSec_appendsSuffix() {
        assertEquals("0 B/s", FormatUtils.formatBytesPerSec(0L))
        assertEquals("2.0 KB/s", FormatUtils.formatBytesPerSec(2048L))
    }

    @Test
    fun formatDuration_formatsSecondsMinutesHours() {
        assertEquals("45s", FormatUtils.formatDuration(45_000L))
        assertEquals("5m 10s", FormatUtils.formatDuration(310_000L))
        assertEquals("2h 30m", FormatUtils.formatDuration(9_000_000L))
    }
}
