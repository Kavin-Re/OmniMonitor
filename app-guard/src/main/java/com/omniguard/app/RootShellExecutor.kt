package com.omniguard.app

import android.content.Context
import com.omnimonitor.app.core.shizuku.PrivilegedResult
import com.omnimonitor.app.core.shizuku.PrivilegedRunner
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor
import java.io.File

/**
 * Root (`su -c`) executor for :app-guard on rooted devices (Magisk / KernelSU).
 * Enables silent T2 enforcement (`pm suspend`, `am force-stop`, `appops`) on boot without Shizuku.
 */
object RootShellExecutor : ShellCommandExecutor {
    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/magisk/su"
    )

    @Volatile
    private var cachedRootAvailable: Boolean = false
    @Volatile
    private var cachedRootCheckedAtMs: Long = 0L

    fun hasSuBinary(): Boolean = SU_PATHS.any { File(it).exists() }

    fun isRootAvailable(): Boolean {
        val now = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
        if (cachedRootCheckedAtMs > 0L && (now - cachedRootCheckedAtMs) < 10_000L) {
            return cachedRootAvailable
        }
        val available = if (!hasSuBinary()) {
            false
        } else {
            val (code, out) = run("id")
            code == 0 && out.contains("uid=0")
        }
        cachedRootAvailable = available
        cachedRootCheckedAtMs = now
        return available
    }

    override fun run(command: String): Pair<Int, String> {
        val result = PrivilegedRunner.root(command)
        if (result.status == PrivilegedResult.Status.TIMED_OUT) return -1 to "Root command timed out"
        return result.exitCode to result.combined
    }

    /**
     * Grants Usage Access, Overlay, and appends OmniGuard's Accessibility watcher additively
     * on rooted devices so Shared Phone protection stays active without manual Settings hunting.
     */
    fun bootstrapSharedPhonePermissions(context: Context): String {
        if (!isRootAvailable()) return "Root (su) not available."
        return bootstrapSharedPhonePermissions(context.packageName, PrivilegedRunner::root)
    }

    /** Stops at the first command that fails. The list of services is written only after it was read in full. */
    internal fun bootstrapSharedPhonePermissions(pkg: String, run: (String) -> PrivilegedResult): String {
        if (!run("appops set $pkg GET_USAGE_STATS allow").ok) return "Root could not grant Usage Access. Setup stopped."
        if (!run("appops set $pkg SYSTEM_ALERT_WINDOW allow").ok) return "Root could not grant the overlay. Setup stopped."
        val watcher = "$pkg/com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService"
        val component = Regex("^[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+$")
        val read = run("settings get secure enabled_accessibility_services")
        val existing = read.stdout.trim().takeIf { it != "null" }.orEmpty()
            .split(":").map { it.trim() }.filter { it.isNotEmpty() }
        if (!read.ok || !existing.all { component.matches(it) }) {
            return "Root could not read the accessibility services. They were left unchanged."
        }
        val updated = (existing + watcher).distinct().joinToString(":")
        if (!run("settings put secure enabled_accessibility_services '$updated'").ok ||
            !run("settings put secure accessibility_enabled 1").ok
        ) {
            return "Root could not turn on the Accessibility watcher."
        }
        return "Root permissions & Accessibility watcher enabled."
    }
}

/**
 * Unified T2 executor: prefers Root (`su`) when available, else falls back to Shizuku.
 */
object PrivilegedShellExecutor : ShellCommandExecutor {
    /** Replaces root and Shizuku in tests. Always null in the app. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var testExecutor: ShellCommandExecutor? = null

    fun isAvailable(): Boolean =
        testExecutor != null || RootShellExecutor.isRootAvailable() || ShizukuShellExecutor.isShizukuAvailable()

    fun modeLabel(): String = when {
        RootShellExecutor.isRootAvailable() -> "Root T2 (su)"
        ShizukuShellExecutor.isShizukuAvailable() -> "Shizuku T2"
        else -> "T1 Overlay Mode"
    }

    override fun run(command: String): Pair<Int, String> {
        testExecutor?.let { return it.run(command) }
        return if (RootShellExecutor.isRootAvailable()) {
            RootShellExecutor.run(command)
        } else {
            ShizukuShellExecutor.run(command)
        }
    }
}
