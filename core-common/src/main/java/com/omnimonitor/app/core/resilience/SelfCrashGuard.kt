package com.omnimonitor.app.core.resilience

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import java.io.File

/**
 * Notices that the app keeps crashing. Android stops restarting a background process that crashes twice within about
 * two minutes, so waiting for a third crash would never see the loop it is meant for.
 */
object SelfCrashGuard {
    private const val CRASH_FILE = "crash_guard.log"
    private const val LOOP_GAP_MS = 2 * 60_000L

    /** A process that lives this long is healthy, and the crashes before it no longer count. */
    const val HEALTHY_AFTER_MS = 10 * 60_000L

    /** Time since the phone started. The wall clock can jump, and a parent's phone may have a wrong one. */
    data class CrashRecord(val bootCount: Int, val elapsedMs: Long)

    @Volatile
    var safeModeActive: Boolean = false
        private set

    /**
     * [surviveShellCrash]: `am crash` from a computer ends the process quietly instead. As a reported crash, two of
     * them would stop Android from starting the background service again.
     */
    fun install(context: Context, surviveShellCrash: Boolean = false) {
        val app = context.applicationContext ?: context
        val crashFile = File(app.filesDir, CRASH_FILE)
        safeModeActive = evaluateSafeMode(readCrashes(crashFile), bootCount(app))
        Handler(Looper.getMainLooper()).postDelayed({ clearCrashHistory(app) }, HEALTHY_AFTER_MS)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (surviveShellCrash && isShellInduced(throwable)) {
                Process.killProcess(Process.myPid())
                return@setDefaultUncaughtExceptionHandler
            }
            runCatching { record(crashFile, bootCount(app), SystemClock.elapsedRealtime(), thread.name, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Android has no constant for it: the class is hidden, and older versions only have the message. */
    fun isShellInduced(throwable: Throwable): Boolean =
        throwable.javaClass.name.endsWith("CrashedByAdbException") ||
            (throwable.javaClass.name.startsWith("android.app.RemoteServiceException") &&
                throwable.message?.contains("shell-induced crash") == true)

    internal fun record(crashFile: File, bootCount: Int, elapsedMs: Long, thread: String, throwable: Throwable) {
        // A message with a line break would look like another crash.
        val what = "$thread|${throwable.javaClass.simpleName}: ${throwable.message}".replace(Regex("[\\r\\n]+"), " ").take(500)
        val kept = if (crashFile.exists()) crashFile.readLines().takeLast(25) else emptyList()
        crashFile.writeText((kept + "$bootCount|$elapsedMs|$what").joinToString("\n", postfix = "\n"))
    }

    /** True when the last two crashes came right after each other. [clearCrashHistory] forgets them after a healthy run. */
    fun evaluateSafeMode(crashes: List<CrashRecord>, bootCount: Int): Boolean {
        val (before, last) = crashes.filter { it.bootCount == bootCount }.takeLast(2).takeIf { it.size == 2 } ?: return false
        return last.elapsedMs - before.elapsedMs in 0L..LOOP_GAP_MS
    }

    /** Lines of an older version started with the wall clock and have no boot count, so they are left out. */
    fun readCrashes(crashFile: File): List<CrashRecord> {
        if (!crashFile.exists()) return emptyList()
        return runCatching {
            crashFile.readLines().mapNotNull { line ->
                val parts = line.split("|", limit = 3)
                val boot = parts[0].toIntOrNull() ?: return@mapNotNull null
                parts.getOrNull(1)?.toLongOrNull()?.let { CrashRecord(boot, it) }
            }
        }.getOrDefault(emptyList())
    }

    fun clearCrashHistory(context: Context) {
        runCatching { File(context.filesDir, CRASH_FILE).delete() }
        safeModeActive = false
    }

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0) }.getOrDefault(0)
}
