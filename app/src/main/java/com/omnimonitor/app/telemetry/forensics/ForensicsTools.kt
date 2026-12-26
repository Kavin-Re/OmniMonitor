package com.omnimonitor.app.telemetry.forensics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipFile

data class DeepSleepSnapshot(
    val elapsedRealtimeMs: Long = 0L,
    val uptimeMs: Long = 0L,
    val deepSleepMs: Long = 0L,
    val deepSleepPercent: Float = 0f
)

data class ExitReasonEntry(
    val processName: String,
    val reason: String,
    val timestampMs: Long,
    val importance: Int,
    val pssKb: Long
)

data class ElfAlignmentReport(
    val apkPath: String,
    val totalNativeLibs: Int,
    val aligned16KbCount: Int,
    val unalignedLibs: List<String>
)

object ForensicsTools {
    private val trackingParams = setOf(
        "fbclid", "gclid", "dclid", "msclkid", "igshid", "mc_cid", "mc_eid",
        "ref_src", "si", "_hsenc", "_hsmi", "mkt_tok", "yclid", "wickedid"
    )

    fun computeDeepSleep(): DeepSleepSnapshot {
        val elapsed = SystemClock.elapsedRealtime()
        val uptime = SystemClock.uptimeMillis()
        val sleep = (elapsed - uptime).coerceAtLeast(0L)
        val pct = if (elapsed > 0L) (sleep.toFloat() / elapsed.toFloat()) * 100f else 0f
        return DeepSleepSnapshot(elapsed, uptime, sleep, pct)
    }

    fun readExitReasons(context: Context): List<ExitReasonEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
        return try {
            am.getHistoricalProcessExitReasons(null, 0, 20).map { info ->
                ExitReasonEntry(
                    processName = info.processName,
                    reason = exitReasonLabel(info.reason),
                    timestampMs = info.timestamp,
                    importance = info.importance,
                    pssKb = info.pss
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun exitReasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LMK"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_STOP"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        else -> "CODE_$reason"
    }

    fun observeCameraBusy(context: Context): Flow<String> = callbackFlow {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (cm == null) {
            trySend("Camera service unavailable")
            awaitClose { }
            return@callbackFlow
        }
        val activeCameras = mutableSetOf<String>()
        val cb = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                val msg = synchronized(activeCameras) {
                    activeCameras.remove(cameraId)
                    if (activeCameras.isEmpty()) "All cameras idle" else "In use: ${activeCameras.joinToString()}"
                }
                trySend(msg)
            }

            override fun onCameraUnavailable(cameraId: String) {
                val msg = synchronized(activeCameras) {
                    activeCameras.add(cameraId)
                    "In use: ${activeCameras.joinToString()}"
                }
                trySend(msg)
            }
        }
        trySend("All cameras idle")
        try {
            cm.registerAvailabilityCallback(cb, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }
        awaitClose {
            try {
                cm.unregisterAvailabilityCallback(cb)
            } catch (_: Exception) {
            }
        }
    }

    fun observeMicRecording(context: Context): Flow<String> = callbackFlow {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                val count = configs?.size ?: 0
                trySend(if (count == 0) "Mic idle" else "$count active audio recording(s)")
            }
        }
        trySend(
            if (am.activeRecordingConfigurations.isEmpty()) "Mic idle"
            else "${am.activeRecordingConfigurations.size} active audio recording(s)"
        )
        try {
            am.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }
        awaitClose {
            try {
                am.unregisterAudioRecordingCallback(cb)
            } catch (_: Exception) {
            }
        }
    }

    fun stripTrackingParams(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val uri = URI(trimmed)
            val query = uri.rawQuery ?: return trimmed
            val kept = query.split("&").filter { pair ->
                val key = pair.substringBefore("=").lowercase(Locale.US)
                !key.startsWith("utm_") && key !in trackingParams
            }
            val newQuery = if (kept.isEmpty()) null else kept.joinToString("&")
            URI(uri.scheme, uri.authority, uri.path, newQuery, uri.fragment).toString()
        } catch (_: Exception) {
            trimmed
        }
    }

    /**
     * Strips JPEG APP1 (EXIF/XMP) metadata segments from a JPEG byte array,
     * removing embedded GPS coordinates and camera metadata.
     */
    fun stripJpegExifMetadata(jpegBytes: ByteArray): ByteArray {
        if (jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
            return jpegBytes
        }
        val out = ByteArrayOutputStream()
        out.write(0xFF)
        out.write(0xD8)
        var pos = 2
        while (pos + 1 < jpegBytes.size) {
            // Skip 0xFF fill bytes per JPEG spec
            while (pos < jpegBytes.size && jpegBytes[pos] != 0xFF.toByte()) {
                out.write(jpegBytes[pos].toInt() and 0xFF)
                pos++
            }
            if (pos + 1 >= jpegBytes.size) break
            while (pos + 1 < jpegBytes.size && jpegBytes[pos + 1] == 0xFF.toByte()) {
                pos++
            }
            if (pos + 1 >= jpegBytes.size) break
            val marker = jpegBytes[pos + 1].toInt() and 0xFF
            if (marker == 0x00 || marker in 0xD0..0xD7 || marker == 0x01) {
                out.write(0xFF)
                out.write(marker)
                pos += 2
                continue
            }
            if (marker == 0xDA || marker == 0xD9) { // SOS or EOI
                out.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            if (pos + 3 >= jpegBytes.size) {
                out.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            val len = ((jpegBytes[pos + 2].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 3].toInt() and 0xFF)
            if (len < 2 || pos + 2 + len > jpegBytes.size) {
                out.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            // Skip APP1 (0xE1) EXIF/XMP
            if (marker != 0xE1) {
                out.write(jpegBytes, pos, 2 + len)
            }
            pos += 2 + len
        }
        return out.toByteArray()
    }

    fun stripExifFromUri(context: Context, uri: Uri): File? {
        return try {
            val maxBytes = 25 * 1024 * 1024
            val bytes = context.contentResolver.openInputStream(uri)?.use { ins ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (total < maxBytes) {
                    val r = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (r <= 0) break
                    baos.write(buf, 0, r)
                    total += r
                }
                baos.toByteArray()
            } ?: return null
            val cleaned = stripJpegExifMetadata(bytes)
            val outFile = File(context.cacheDir, "stripped_${System.currentTimeMillis()}.jpg")
            outFile.writeBytes(cleaned)
            outFile
        } catch (_: Exception) {
            null
        }
    }

    fun scanOwnApk16KbAlignment(context: Context): ElfAlignmentReport {
        val apkPath = context.applicationInfo.sourceDir
        return scanApkElf16KbAlignment(File(apkPath))
    }

    fun scanApkElf16KbAlignment(apkFile: File): ElfAlignmentReport {
        var total = 0
        var aligned = 0
        val unaligned = mutableListOf<String>()
        try {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.name.endsWith(".so") && entry.name.contains("arm64-v8a")) {
                        total++
                        // Bounded header read (64 KB) prevents zip-bomb OOM when parsing ELF headers.
                        val headerBytes = zip.getInputStream(entry).use { ins ->
                            val buf = ByteArray(65536)
                            var off = 0
                            while (off < buf.size) {
                                val r = ins.read(buf, off, buf.size - off)
                                if (r <= 0) break
                                off += r
                            }
                            buf.copyOf(off)
                        }
                        val ok = isElf64Aligned16Kb(headerBytes)
                        if (ok) aligned++ else unaligned += entry.name.substringAfterLast('/')
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ElfAlignmentReport(apkFile.absolutePath, total, aligned, unaligned)
    }

    fun isElf64Aligned16Kb(bytes: ByteArray): Boolean {
        if (bytes.size < 64) return false
        // ELF magic + 64-bit class (2) + little endian (1)
        if (bytes[0] != 0x7F.toByte() || bytes[1] != 'E'.code.toByte() ||
            bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
            bytes[4] != 2.toByte() || bytes[5] != 1.toByte()
        ) return false

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val ePhoff = buf.getLong(32)
        val ePhentsize = buf.getShort(54).toInt() and 0xFFFF
        val ePhnum = buf.getShort(56).toInt() and 0xFFFF
        if (ePhoff < 0L || ePhentsize < 56) return false

        var foundLoad = false
        for (i in 0 until ePhnum) {
            val offLong = ePhoff + i.toLong() * ePhentsize.toLong()
            if (offLong < 0L || offLong + 56L > bytes.size.toLong()) break
            val off = offLong.toInt()
            val pType = buf.getInt(off)
            if (pType == 1) { // PT_LOAD
                foundLoad = true
                val pAlign = buf.getLong(off + 48)
                if (pAlign < 16384L) return false
            }
        }
        return foundLoad
    }
}
