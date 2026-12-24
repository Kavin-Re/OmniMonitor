package com.omnimonitor.app.core.security

import com.omnimonitor.app.core.diagnostics.SensorsAndToolsDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DepthPass5And6Test {
    @Test
    fun apkStreamInspector_detectsFrameworks_andZipBombGuard() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("lib/arm64-v8a/libflutter.so"))
            zos.write(ByteArray(128))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write("http://example.com/api".toByteArray())
            zos.closeEntry()
        }
        val audit = BinaryAndSecurityDepth.inspectApkStream(ByteArrayInputStream(baos.toByteArray()), maxInflatedBytes = 10_000L)
        assertFalse(audit.zipBombDetected)
        assertTrue("Flutter" in audit.detectedFrameworks)
        assertEquals(1, audit.possibleHttpStringsCount)

        val bombAudit = BinaryAndSecurityDepth.inspectApkStream(ByteArrayInputStream(baos.toByteArray()), maxInflatedBytes = 32L)
        assertTrue(bombAudit.zipBombDetected)
    }

    @Test
    fun elf16KbAlignment_andPermissionCreep_work() {
        val elf = ByteArray(128)
        elf[0] = 0x7F; elf[1] = 'E'.code.toByte(); elf[2] = 'L'.code.toByte(); elf[3] = 'F'.code.toByte()
        elf[4] = 2 // 64-bit
        val bb = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(32, 64L) // e_phoff
        bb.putShort(54, 56) // e_phentsize
        bb.putShort(56, 1)  // e_phnum
        bb.putInt(64, 1)    // PT_LOAD
        bb.putLong(64 + 48, 16_384L)
        assertTrue(BinaryAndSecurityDepth.isElf16KbAligned(elf))

        bb.putLong(64 + 48, 4_096L)
        assertFalse(BinaryAndSecurityDepth.isElf16KbAligned(elf))

        val unknownBaseline = BinaryAndSecurityDepth.diffPermissions(null, setOf("INTERNET"))
        assertFalse(unknownBaseline.baselineKnown)
    }

    @Test
    fun urlTrackerStripper_andBaroAltitudeWork() {
        val cleaned = SensorsAndToolsDepth.stripTrackingParams("https://example.com/post?id=42&utm_source=x&fbclid=123#top")
        assertEquals("https://example.com/post?id=42#top", cleaned)
        assertEquals(0.0, SensorsAndToolsDepth.pressureToAltitudeMeters(1013.25, 1013.25), 0.1)
    }
}
