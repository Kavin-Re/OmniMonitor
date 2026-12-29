package com.omnimonitor.app.telemetry.cpuram

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor
import java.io.File

data class CpuRamSnapshot(
    val cpuUsagePercent: Float? = null,
    val appCpuTimeMs: Long = 0L,
    val cpuCores: Int = Runtime.getRuntime().availableProcessors(),
    val loadAverage: String = "Restricted",
    val systemCpuRestricted: Boolean = false,
    val totalRamBytes: Long = 0L,
    val availableRamBytes: Long = 0L,
    val usedRamBytes: Long = 0L,
    val isLowMemory: Boolean = false,
    val currentCpuFreqMhz: Int? = null
)

class CpuRamTelemetry(private val context: Context) {
    private var prevIdle: Long = 0L
    private var prevTotal: Long = 0L
    private var procStatDenied: Boolean = false
    private var procLoadAvgDenied: Boolean = false
    private var lastShizukuSampleMs: Long = 0L
    private var cachedShizukuStat: String? = null
    private var cachedShizukuLoad: String? = null

    fun sample(): CpuRamSnapshot {
        val (shizukuStat, shizukuLoad) = sampleShizukuCombinedIfNeeded()
        val cpuPercent = readCpuUsagePercent(shizukuStat) ?: readCpuFreqFallbackPercent()
        val loadAvg = readLoadAverage(shizukuLoad)
        val curMhz = readCpuFreqMhz()
        val appCpuMs = Process.getElapsedCpuTime()

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalRam = memInfo.totalMem
        val availRam = memInfo.availMem
        val usedRam = (totalRam - availRam).coerceAtLeast(0L)

        return CpuRamSnapshot(
            cpuUsagePercent = cpuPercent,
            appCpuTimeMs = appCpuMs,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            loadAverage = loadAvg,
            systemCpuRestricted = procStatDenied && !ShizukuShellExecutor.isShizukuAvailable(),
            totalRamBytes = totalRam,
            availableRamBytes = availRam,
            usedRamBytes = usedRam,
            isLowMemory = memInfo.lowMemory,
            currentCpuFreqMhz = curMhz
        )
    }

    private fun sampleShizukuCombinedIfNeeded(): Pair<String?, String?> {
        if ((!procStatDenied && !procLoadAvgDenied) || !ShizukuShellExecutor.isShizukuAvailable()) {
            return cachedShizukuStat to cachedShizukuLoad
        }
        val now = System.currentTimeMillis()
        if (now - lastShizukuSampleMs < 3_000L) {
            return cachedShizukuStat to cachedShizukuLoad
        }
        lastShizukuSampleMs = now
        val (code, out) = ShizukuShellExecutor.run("head -n 1 /proc/stat && echo --- && cat /proc/loadavg")
        if (code == 0 && out.isNotBlank()) {
            val parts = out.split("---")
            cachedShizukuStat = parts.getOrNull(0)?.trim()?.lineSequence()?.firstOrNull()?.takeIf { it.startsWith("cpu") }
            cachedShizukuLoad = parts.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.split(Regex("\\s+"))?.take(3)?.joinToString(" ")
        }
        return cachedShizukuStat to cachedShizukuLoad
    }

    private fun readCpuUsagePercent(shizukuStat: String?): Float? {
        val statLine = readProcStatLine(shizukuStat) ?: return null
        val parts = statLine.trim().split(Regex("\\s+"))
        if (parts.size < 5) return null
        val values = parts.drop(1).mapNotNull { it.toLongOrNull() }
        val idle = values.getOrElse(3) { 0L } + values.getOrElse(4) { 0L }
        val total = values.sum()

        val isFirstSample = prevTotal == 0L
        val diffIdle = idle - prevIdle
        val diffTotal = total - prevTotal
        prevIdle = idle
        prevTotal = total

        return if (isFirstSample || diffTotal <= 0L) null
        else (((diffTotal - diffIdle).toFloat() / diffTotal.toFloat()) * 100f).coerceIn(0f, 100f)
    }

    private fun readProcStatLine(shizukuStat: String?): String? {
        if (!procStatDenied) {
            try {
                val file = File("/proc/stat")
                if (file.canRead()) {
                    return file.bufferedReader().use { it.readLine() }
                }
                procStatDenied = true
            } catch (_: Exception) {
                procStatDenied = true
            }
        }
        return shizukuStat
    }

    private fun readCpuFreqMhz(): Int? {
        return runCatching {
            val f = File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq")
            if (f.canRead()) (f.readText().trim().toLongOrNull()?.div(1000L))?.toInt() else null
        }.getOrNull()
    }

    private fun readCpuFreqFallbackPercent(): Float? {
        return runCatching {
            val curFile = File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq")
            val maxFile = File("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq")
            if (!curFile.canRead() || !maxFile.canRead()) return@runCatching null
            val cur = curFile.readText().trim().toFloatOrNull() ?: return@runCatching null
            val max = maxFile.readText().trim().toFloatOrNull() ?: return@runCatching null
            if (max <= 0f) null else ((cur / max) * 100f).coerceIn(0f, 100f)
        }.getOrNull()
    }

    private fun readLoadAverage(shizukuLoad: String?): String {
        if (!procLoadAvgDenied) {
            try {
                val file = File("/proc/loadavg")
                if (file.canRead()) {
                    val line = file.bufferedReader().use { it.readLine() } ?: return "Unavailable"
                    return line.trim().split(Regex("\\s+")).take(3).joinToString(" ")
                }
                procLoadAvgDenied = true
            } catch (_: Exception) {
                procLoadAvgDenied = true
            }
        }
        if (!shizukuLoad.isNullOrBlank()) return shizukuLoad
        return readCpuFreqMhz()?.let { "cpufreq ${it} MHz" } ?: "Restricted (SELinux)"
    }
}
