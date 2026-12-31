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
        val fragIdx = trimmed.indexOf('#')
        val withoutFrag = if (fragIdx >= 0) trimmed.substring(0, fragIdx) else trimmed
        val fragment = if (fragIdx >= 0) trimmed.substring(fragIdx) else ""
        val qIdx = withoutFrag.indexOf('?')
        if (qIdx < 0) return trimmed
        val base = withoutFrag.substring(0, qIdx)
        val rawQuery = withoutFrag.substring(qIdx + 1)
        if (rawQuery.isEmpty()) return "$base$fragment"
        val kept = rawQuery.split("&").filter { pair ->
            pair.isNotEmpty() && run {
                val key = pair.substringBefore("=").lowercase(Locale.US)
                !key.startsWith("utm_") && key !in trackingParams
            }
        }
        return if (kept.isEmpty()) "$base$fragment" else "$base?${kept.joinToString("&")}$fragment"
    }

    private const val MAX_IMAGE_BYTES = 25 * 1024 * 1024
    private val ICC_PROFILE = "ICC_PROFILE".toByteArray()

    /**
     * Copies only what is needed to show the picture. Location, camera details, captions, previews and anything
     * after the end of the picture are left out. Fails when the bytes are not a complete JPEG.
     */
    fun stripJpegMetadata(jpeg: ByteArray): ByteArray {
        fun byteAt(i: Int): Int = if (i < jpeg.size) jpeg[i].toInt() and 0xFF else throw IllegalArgumentException("The picture is damaged.")
        require(jpeg.size >= 4 && byteAt(0) == 0xFF && byteAt(1) == 0xD8) { "This is not a JPEG picture." }
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)
        var pos = 2
        while (true) {
            require(byteAt(pos) == 0xFF) { "The picture is damaged." }
            while (byteAt(pos + 1) == 0xFF) pos++ // Fill bytes.
            val marker = byteAt(pos + 1)
            if (marker == 0xD9) {
                out.write(jpeg, pos, 2)
                return out.toByteArray()
            }
            val length = (byteAt(pos + 2) shl 8) or byteAt(pos + 3)
            require(length >= 2 && pos + 2 + length <= jpeg.size) { "The picture is damaged." }
            var end = pos + 2 + length
            if (marker == 0xDA) { // The picture data runs until the next real marker.
                while (byteAt(end) != 0xFF || byteAt(end + 1) == 0x00 || byteAt(end + 1) in 0xD0..0xD7) end++
            }
            if (isNeeded(marker, jpeg, pos + 4)) out.write(jpeg, pos, end - pos)
            pos = end
        }
    }

    private fun isNeeded(marker: Int, jpeg: ByteArray, contentAt: Int): Boolean = when (marker) {
        in 0xC0..0xCF, 0xDA, 0xDB, 0xDD -> true
        0xE0, 0xEE -> true // JFIF and Adobe: they say how colours are stored.
        0xE2 -> ICC_PROFILE.indices.all { jpeg.getOrNull(contentAt + it) == ICC_PROFILE[it] }
        else -> false
    }

    /** Throws with a message for the user when the picture cannot be cleaned. */
    fun stripPhoto(context: Context, uri: Uri): File {
        val bytes = checkNotNull(context.contentResolver.openInputStream(uri)) { "The picture could not be opened." }.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(out.size() + n <= MAX_IMAGE_BYTES) { "The picture is larger than 25 MB." }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val cleaned = stripJpegMetadata(bytes)
        val dir = File(context.cacheDir, "atis_reports").apply { mkdirs() }
        return File(dir, "stripped_${System.currentTimeMillis()}.jpg").apply { writeBytes(cleaned) }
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
