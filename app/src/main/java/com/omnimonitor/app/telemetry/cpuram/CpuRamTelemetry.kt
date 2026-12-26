package com.omnimonitor.app.telemetry.cpuram

import android.app.ActivityManager
import android.content.Context
import android.os.Process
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
    val isLowMemory: Boolean = false
)

class CpuRamTelemetry(private val context: Context) {
    private var prevIdle: Long = 0L
    private var prevTotal: Long = 0L
    private var procStatDenied: Boolean = false
    private var procLoadAvgDenied: Boolean = false

    fun sample(): CpuRamSnapshot {
        val cpuPercent = if (procStatDenied) null else readCpuUsagePercent()
        val loadAvg = if (procLoadAvgDenied) "Restricted (SELinux)" else readLoadAverage()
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
            systemCpuRestricted = procStatDenied,
            totalRamBytes = totalRam,
            availableRamBytes = availRam,
            usedRamBytes = usedRam,
            isLowMemory = memInfo.lowMemory
        )
    }

    private fun readCpuUsagePercent(): Float? {
        return try {
            val file = File("/proc/stat")
            if (!file.canRead()) {
                procStatDenied = true
                return null
            }
            val line = file.bufferedReader().use { it.readLine() } ?: return null
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 5) return null
            val values = parts.drop(1).mapNotNull { it.toLongOrNull() }
            val idle = values.getOrElse(3) { 0L } + values.getOrElse(4) { 0L }
            val total = values.sum()

            val isFirstSample = prevTotal == 0L
            val diffIdle = idle - prevIdle
            val diffTotal = total - prevTotal
            prevIdle = idle
            prevTotal = total

            if (isFirstSample || diffTotal <= 0L) null
            else (((diffTotal - diffIdle).toFloat() / diffTotal.toFloat()) * 100f).coerceIn(0f, 100f)
        } catch (_: Exception) {
            procStatDenied = true
            null
        }
    }

    private fun readLoadAverage(): String {
        return try {
            val file = File("/proc/loadavg")
            if (!file.canRead()) {
                procLoadAvgDenied = true
                return "Restricted (SELinux)"
            }
            val line = file.bufferedReader().use { it.readLine() } ?: return "Unavailable"
            line.trim().split(Regex("\\s+")).take(3).joinToString(" ")
        } catch (_: Exception) {
            procLoadAvgDenied = true
            "Restricted (SELinux)"
        }
    }
}
