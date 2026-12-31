package com.omnimonitor.app.core.shizuku

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

data class ShizukuStatus(
    val isInstalled: Boolean = false,
    val isBinderAlive: Boolean = false,
    val hasPermission: Boolean = false
)

object ShizukuBridge {
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private var deathListener: Shizuku.OnBinderDeadListener? = null
    private var receivedListener: Shizuku.OnBinderReceivedListener? = null

    fun inspect(context: Context): ShizukuStatus {
        val installed = try {
            context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
        val granted = if (alive) {
            try {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        return ShizukuStatus(
            isInstalled = installed,
            isBinderAlive = alive,
            hasPermission = granted
        )
    }

    /** Reports false when Shizuku stops and true when it is there again. Replaces the previous watcher. */
    fun watchBinder(onChange: (Boolean) -> Unit) {
        try {
            deathListener?.let { Shizuku.removeBinderDeadListener(it) }
            receivedListener?.let { Shizuku.removeBinderReceivedListener(it) }
            val died = Shizuku.OnBinderDeadListener { onChange(false) }
            val received = Shizuku.OnBinderReceivedListener { onChange(true) }
            deathListener = died
            receivedListener = received
            Shizuku.addBinderDeadListener(died)
            Shizuku.addBinderReceivedListener(received)
        } catch (_: Exception) {
        }
    }

    fun requestPermission(requestCode: Int = 1001) {
        try {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
            }
        } catch (_: Exception) {
        }
    }

    /** The lines the command printed, or null when it did not run to its end. */
    fun runCommand(cmd: Array<String>): List<String>? {
        val result = PrivilegedRunner.shizuku(*cmd)
        return if (result.exitCode < 0) null else result.stdout.lines().dropLastWhile { it.isEmpty() }
    }
}
