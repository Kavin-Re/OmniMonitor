package com.omnimonitor.app.telemetry.forensics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ForensicsTest {
    @Test
    fun stripTrackingParams_removesUtmAndClickIdsPreservingContentParams() {
        val cleaned = ForensicsTools.stripTrackingParams(
            "https://example.com/item?id=42&utm_source=news&fbclid=abc&gclid=xyz"
        )
        assertEquals("https://example.com/item?id=42", cleaned)
    }

    @Test
    fun stripTrackingParams_preservesPercentEncodingAndFragment() {
        val cleaned = ForensicsTools.stripTrackingParams(
            "https://example.com/search?q=hello%20world&utm_medium=social#top%20section"
        )
        assertEquals("https://example.com/search?q=hello%20world#top%20section", cleaned)
    }

    @Test
    fun stripJpegExifMetadata_removesApp1Segment() {
        // SOI (FF D8) + APP1 (FF E1, len=4, "EX") + EOI (FF D9)
        val jpegWithExif = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x04, 'E'.code.toByte(), 'X'.code.toByte(),
            0xFF.toByte(), 0xD9.toByte()
        )
        val stripped = ForensicsTools.stripJpegExifMetadata(jpegWithExif)
        assertEquals(4, stripped.size)
        assertFalse(stripped.contains(0xE1.toByte()))
    }
}
