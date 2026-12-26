package com.omnimonitor.app.core.database

import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.timeline.TimelineComparisonEngine
import com.omnimonitor.app.telemetry.firewall.DnsNxdomainBuilder
import com.omnimonitor.app.telemetry.storage.StorageCleaner
import com.omnimonitor.app.telemetry.storage.StorageForensicsDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import kotlin.io.path.createTempDirectory

class Batch4SecurityStorageDbTest {

    @Test
    fun dnsNxdomainBuilder_stripsTrailingEdns0AndFixesLengths() {
        // Build a minimal IPv4 (20B) + UDP (8B) + DNS Header (12B) + Question ("a.com\0" = 7B + 4B = 11B) + 11B trailing OPT RR
        val totalLen = 20 + 8 + 12 + 11 + 11
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45.toByte() // IPv4, IHL=5 (20B)
        ByteBuffer.wrap(pkt, 2, 2).putShort(totalLen.toShort())
        pkt[9] = 17 // UDP
        pkt[12] = 10; pkt[13] = 0; pkt[14] = 0; pkt[15] = 2
        pkt[16] = 8; pkt[17] = 8; pkt[18] = 8; pkt[19] = 8
        // UDP src=12345, dst=53, len=totalLen-20
        ByteBuffer.wrap(pkt, 20, 2).putShort(12345.toShort())
        ByteBuffer.wrap(pkt, 22, 2).putShort(53.toShort())
        ByteBuffer.wrap(pkt, 24, 2).putShort((totalLen - 20).toShort())
        // DNS QDCOUNT=1, ARCOUNT=1
        pkt[32] = 0; pkt[33] = 1
        pkt[38] = 0; pkt[39] = 1
        // QNAME: \x01a\x03com\x00
        pkt[40] = 1; pkt[41] = 'a'.code.toByte()
        pkt[42] = 3; pkt[43] = 'c'.code.toByte(); pkt[44] = 'o'.code.toByte(); pkt[45] = 'm'.code.toByte()
        pkt[46] = 0
        // QTYPE=1, QCLASS=1
        pkt[48] = 1; pkt[50] = 1

        val resp = DnsNxdomainBuilder.buildNxdomainResponse(pkt, totalLen)
        assertNotNull(resp)
        val expectedTrimmed = 20 + 8 + 12 + 11 // 51 bytes (OPT stripped)
        assertEquals(expectedTrimmed, resp!!.size)
        val ipTotal = ByteBuffer.wrap(resp, 2, 2).short.toInt() and 0xFFFF
        val udpLen = ByteBuffer.wrap(resp, 24, 2).short.toInt() and 0xFFFF
        assertEquals(expectedTrimmed, ipTotal)
        assertEquals(expectedTrimmed - 20, udpLen)
        assertEquals(0x83.toByte(), resp[28 + 3]) // RA=1, RCODE=3
    }

    @Test
    fun storageForensics_allowsZipOfficeExtensions_andProtectsSensitiveDirs() {
        val pkHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertNull(StorageForensicsDepth.checkMagicMismatch("report.docx", pkHeader))
        assertNull(StorageForensicsDepth.checkMagicMismatch("sheet.xlsx", pkHeader))
        assertNull(StorageForensicsDepth.checkMagicMismatch("book.epub", pkHeader))
        assertNotNull(StorageForensicsDepth.checkMagicMismatch("fake.pdf", pkHeader))

        val tmpDir = createTempDirectory("storage_cleaner_test").toFile()
        try {
            val dbDir = File(tmpDir, "databases").apply { mkdirs() }
            val protected1 = File(dbDir, "a.db").apply { writeBytes(ByteArray(5000) { 1 }) }
            val protected2 = File(dbDir, "b.db").apply { writeBytes(ByteArray(5000) { 1 }) }
            assertTrue(StorageForensicsDepth.isProtectedPath(protected1.absolutePath))

            val publicDir = File(tmpDir, "downloads").apply { mkdirs() }
            val sameBytes = ByteArray(5000) { (it % 251).toByte() }
            File(publicDir, "dup1.bin").writeBytes(sameBytes)
            File(publicDir, "dup2.bin").writeBytes(sameBytes)

            val report = StorageCleaner.scanDirectory(tmpDir, maxFiles = 100)
            assertEquals(2, report.scannedFilesCount) // databases/* skipped
            assertEquals(1, report.duplicateGroups.size)
            assertFalse(report.duplicateGroups.first().paths.any { it.contains("databases") })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun timelineComparisonEngine_countsScreenTypeWithScreenOnSummary() {
        val events = listOf(
            DeviceEventEntity(timestampUtc = 1000L, elapsedRealtimeMs = 100L, bootId = "b1", eventType = "SCREEN", summary = "SCREEN_ON", source = "usage"),
            DeviceEventEntity(timestampUtc = 2000L, elapsedRealtimeMs = 200L, bootId = "b1", eventType = "SCREEN", summary = "SCREEN_OFF", source = "usage"),
            DeviceEventEntity(timestampUtc = 3000L, elapsedRealtimeMs = 300L, bootId = "b1", eventType = "SCREEN_ON", summary = "legacy", source = "usage")
        )
        val summary = TimelineComparisonEngine.summarize("Window", events)
        assertEquals(2, summary.screenOnEvents)
    }

    @Test
    fun omniNotificationRouter_cooldownRespectsWindow() {
        val key = "test_router_key_${System.nanoTime()}"
        assertTrue(OmniNotificationRouter.shouldNotify(key, 60_000L, nowMs = 100_000L))
        assertFalse(OmniNotificationRouter.shouldNotify(key, 60_000L, nowMs = 120_000L))
        assertTrue(OmniNotificationRouter.shouldNotify(key, 60_000L, nowMs = 160_001L))
    }
}
