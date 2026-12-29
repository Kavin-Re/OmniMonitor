package com.omnimonitor.app.core.resilience

import android.content.Context
import java.io.File

object SelfCrashGuard {
    private const val CRASH_FILE = "crash_guard.log"
    private const val CRASH_WINDOW_MS = 60_000L
    private const val CRASH_LOOP_THRESHOLD = 3

    @Volatile
    var safeModeActive: Boolean = false
        private set

    fun install(context: Context) {
        val crashFile = File(context.filesDir, CRASH_FILE)
        safeModeActive = evaluateSafeMode(readCrashTimestamps(crashFile), System.currentTimeMillis())

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val now = System.currentTimeMillis()
                val line = "$now|${thread.name}|${throwable::class.java.simpleName}: ${throwable.message}\n"
                if (crashFile.exists() && crashFile.length() > 16_384L) {
                    val kept = crashFile.readLines().takeLast(25).joinToString("\n")
                    crashFile.writeText(if (kept.isEmpty()) line else "$kept\n$line")
                } else {
                    crashFile.appendText(line)
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun evaluateSafeMode(timestampsMs: List<Long>, nowMs: Long): Boolean {
        return timestampsMs.count { nowMs - it in 0L..CRASH_WINDOW_MS } >= CRASH_LOOP_THRESHOLD
    }

    fun readCrashTimestamps(crashFile: File): List<Long> {
        if (!crashFile.exists()) return emptyList()
        return runCatching {
            crashFile.readLines().mapNotNull { it.substringBefore("|").toLongOrNull() }
        }.getOrDefault(emptyList())
    }

    fun clearCrashHistory(context: Context) {
        runCatching { File(context.filesDir, CRASH_FILE).delete() }
        safeModeActive = false
    }
}
