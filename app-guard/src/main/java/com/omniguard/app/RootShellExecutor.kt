package com.omniguard.app

import android.content.Context
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor
import java.io.File
import java.util.concurrent.TimeUnit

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

    fun hasSuBinary(): Boolean = SU_PATHS.any { File(it).exists() }

    fun isRootAvailable(): Boolean {
        if (!hasSuBinary()) return false
        val (code, out) = run("id")
        return code == 0 && out.contains("uid=0")
    }

    override fun run(command: String): Pair<Int, String> {
        var process: Process? = null
        return runCatching {
            process = ProcessBuilder("su", "-c", command).start()
            val proc = process!!
            val finished = proc.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return -1 to "Root command timed out"
            }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val err = proc.errorStream.bufferedReader().use { it.readText() }
            proc.exitValue() to (out + err).trim()
        }.getOrElse {
            -1 to (it.message ?: "Root execution failed")
        }.also {
            runCatching { process?.destroy() }
        }
    }

    /**
     * Grants Usage Access, Overlay, and appends OmniGuard's Accessibility watcher additively
     * on rooted devices so Shared Phone protection stays active without manual Settings hunting.
     */
    fun bootstrapSharedPhonePermissions(context: Context): String {
        if (!isRootAvailable()) return "Root (su) not available."
        val pkg = context.packageName
        run("appops set $pkg GET_USAGE_STATS allow")
        run("appops set $pkg SYSTEM_ALERT_WINDOW allow")
        val a11yComp = "$pkg/com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService"
        val (_, currentRaw) = run("settings get secure enabled_accessibility_services")
        val current = currentRaw.trim().takeIf { it != "null" && it.isNotBlank() }
        val updated = if (current == null) {
            a11yComp
        } else if (current.split(":").contains(a11yComp)) {
            current
        } else {
            "$current:$a11yComp"
        }
        run("settings put secure enabled_accessibility_services '$updated'")
        run("settings put secure accessibility_enabled 1")
        return "Root permissions & Accessibility watcher enabled."
    }
}

/**
 * Unified T2 executor: prefers Root (`su`) when available, else falls back to Shizuku.
 */
object PrivilegedShellExecutor : ShellCommandExecutor {
    fun isAvailable(): Boolean =
        RootShellExecutor.isRootAvailable() || ShizukuShellExecutor.isShizukuAvailable()

    fun modeLabel(): String = when {
        RootShellExecutor.isRootAvailable() -> "Root T2 (su)"
        ShizukuShellExecutor.isShizukuAvailable() -> "Shizuku T2"
        else -> "T1 Overlay Mode"
    }

    override fun run(command: String): Pair<Int, String> {
        return if (RootShellExecutor.isRootAvailable()) {
            RootShellExecutor.run(command)
        } else {
            ShizukuShellExecutor.run(command)
        }
    }
}
