package com.omnimonitor.app.core.security

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

data class ApkBinaryAudit(
    val totalInflatedBytes: Long,
    val zipBombDetected: Boolean,
    val detectedFrameworks: Set<String>,
    val elf16KbAligned: Boolean?,
    val possibleHttpStringsCount: Int
)

data class PermissionCreepDiff(
    val baselineKnown: Boolean,
    val addedPermissions: Set<String>,
    val removedPermissions: Set<String>,
    val note: String
)

object BinaryAndSecurityDepth {
    const val MAX_INFLATED_BYTES = 256L * 1024L * 1024L

    fun inspectApkStream(apkStream: InputStream, maxInflatedBytes: Long = MAX_INFLATED_BYTES): ApkBinaryAudit {
        var totalInflated = 0L
        var zipBomb = false
        val frameworks = mutableSetOf<String>()
        var possibleHttp = 0
        var elfAligned: Boolean? = null
        val buf = ByteArray(16 * 1024)

        ZipInputStream(apkStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                when {
                    name.endsWith("libflutter.so") -> frameworks += "Flutter"
                    name.endsWith("libreactnativejni.so") -> frameworks += "React Native"
                    name.endsWith("libunity.so") -> frameworks += "Unity"
                    name.endsWith("libcronet.so") -> frameworks += "Cronet"
                }
                while (true) {
                    val read = zis.read(buf)
                    if (read <= 0) break
                    totalInflated += read
                    if (totalInflated > maxInflatedBytes) {
                        zipBomb = true
                        break
                    }
                    if (name.endsWith(".dex")) {
                        val chunkStr = String(buf, 0, read, Charsets.ISO_8859_1)
                        if ("http://" in chunkStr) possibleHttp++
                    }
                    if (elfAligned == null && name.endsWith(".so") && read >= 64) {
                        elfAligned = isElf16KbAligned(buf.copyOf(read))
                    }
                }
                zis.closeEntry()
                if (zipBomb) break
            }
        }
        return ApkBinaryAudit(
            totalInflatedBytes = totalInflated,
            zipBombDetected = zipBomb,
            detectedFrameworks = frameworks,
            elf16KbAligned = elfAligned,
            possibleHttpStringsCount = possibleHttp
        )
    }

    /**
     * Checks ELF64 PT_LOAD p_align >= 16384 (16 KB) using Long arithmetic.
     */
    fun isElf16KbAligned(elfHeaderAndPhdrs: ByteArray): Boolean {
        if (elfHeaderAndPhdrs.size < 64) return false
        if (elfHeaderAndPhdrs[0] != 0x7F.toByte() ||
            elfHeaderAndPhdrs[1] != 'E'.code.toByte() ||
            elfHeaderAndPhdrs[2] != 'L'.code.toByte() ||
            elfHeaderAndPhdrs[3] != 'F'.code.toByte()
        ) return false
        val is64Bit = elfHeaderAndPhdrs[4].toInt() == 2
        if (!is64Bit) return true // 32-bit check N/A for 64-bit 16KB requirement
        val bb = ByteBuffer.wrap(elfHeaderAndPhdrs).order(ByteOrder.LITTLE_ENDIAN)
        val ePhoff = bb.getLong(32)
        val ePhentsize = bb.getShort(54).toInt() and 0xFFFF
        val ePhnum = bb.getShort(56).toInt() and 0xFFFF
        if (ePhoff < 0 || ePhentsize < 56) return false

        for (i in 0 until ePhnum) {
            val off = ePhoff + i.toLong() * ePhentsize.toLong()
            if (off + 56L > elfHeaderAndPhdrs.size) break
            val pType = bb.getInt(off.toInt())
            if (pType == 1) { // PT_LOAD
                val pAlign = bb.getLong((off + 48L).toInt())
                if (pAlign < 16_384L) return false
            }
        }
        return true
    }

    fun diffPermissions(previous: Set<String>?, current: Set<String>): PermissionCreepDiff {
        if (previous == null) {
            return PermissionCreepDiff(
                baselineKnown = false,
                addedPermissions = emptySet(),
                removedPermissions = emptySet(),
                note = "Before first snapshot unknown"
            )
        }
        return PermissionCreepDiff(
            baselineKnown = true,
            addedPermissions = current - previous,
            removedPermissions = previous - current,
            note = "Compared against prior snapshot"
        )
    }
}
