package com.omnimonitor.app.telemetry.logs

import com.omnimonitor.app.core.shizuku.ShizukuBridge

data class LogEntry(
    val level: String,
    val rawLine: String
)

class SystemLogReader {
    fun readRecent(limit: Int = 150): List<LogEntry> {
        val cmd = arrayOf("logcat", "-d", "-t", limit.toString(), "-v", "brief")
        val shizukuLines = ShizukuBridge.runCommand(cmd)
        if (shizukuLines != null) {
            return parseLines(shizukuLines)
        }

        return try {
            val process = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .start()
            val lines = com.omnimonitor.app.core.shizuku.BoundedProcess.await(process).stdout
                .lines().dropLastWhile { it.isEmpty() }
            parseLines(lines)
        } catch (e: Exception) {
            listOf(LogEntry("E", "Unable to read logcat: ${e.message}"))
        }
    }

    private fun parseLines(lines: List<String>): List<LogEntry> {
        return lines.reversed().map { line ->
            val level = when {
                line.startsWith("E/") -> "E"
                line.startsWith("W/") -> "W"
                line.startsWith("I/") -> "I"
                line.startsWith("D/") -> "D"
                else -> "V"
            }
            LogEntry(level = level, rawLine = line)
        }
    }
}
