package com.omnimonitor.app.telemetry.storage

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class StorageCleanerTest {
    @Test
    fun scanDirectory_detectsDuplicatesByContent() {
        val dir = createTempDirectory("omnimonitor_stor").toFile()
        try {
            val content = ByteArray(8192) { 42 }
            File(dir, "a.bin").writeBytes(content)
            File(dir, "b.bin").writeBytes(content)
            File(dir, "c.bin").writeBytes(ByteArray(8192) { 7 })

            val report = StorageCleaner.scanDirectory(dir)
            assertEquals(3, report.scannedFilesCount)
            assertEquals(1, report.duplicateGroups.size)
            assertEquals(2, report.duplicateGroups.first().paths.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
