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

    fun sample(): CpuRamSnapshot {
        val cpuPercent = readCpuUsagePercent() ?: readCpuFreqFallbackPercent()
        val loadAvg = readLoadAverage()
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

    private fun readCpuUsagePercent(): Float? {
        val statLine = readProcStatLine() ?: return null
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

    private fun readProcStatLine(): String? {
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
        if (ShizukuShellExecutor.isShizukuAvailable()) {
            val (code, out) = ShizukuShellExecutor.run("head -n 1 /proc/stat")
            if (code == 0 && out.startsWith("cpu")) return out.lineSequence().firstOrNull()
        }
        return null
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

    private fun readLoadAverage(): String {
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
        if (ShizukuShellExecutor.isShizukuAvailable()) {
            val (code, out) = ShizukuShellExecutor.run("cat /proc/loadavg")
            if (code == 0 && out.isNotBlank()) {
                return out.trim().split(Regex("\\s+")).take(3).joinToString(" ")
            }
        }
        return readCpuFreqMhz()?.let { "cpufreq ${it} MHz" } ?: "Restricted (SELinux)"
    }
}
