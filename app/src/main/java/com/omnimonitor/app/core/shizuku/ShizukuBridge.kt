package com.omnimonitor.app.core.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku

data class ShizukuStatus(
    val isInstalled: Boolean = false,
    val isBinderAlive: Boolean = false,
    val hasPermission: Boolean = false
)

object ShizukuBridge {
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private var deathListener: Shizuku.OnBinderDeadListener? = null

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

    fun registerDeathRecipient(onDead: () -> Unit) {
        try {
            deathListener?.let { Shizuku.removeBinderDeadListener(it) }
            val listener = Shizuku.OnBinderDeadListener { onDead() }
            deathListener = listener
            Shizuku.addBinderDeadListener(listener)

            // Also attach IBinder.DeathRecipient directly if binder is available
            val binder: IBinder? = Shizuku.getBinder()
            binder?.linkToDeath({ onDead() }, 0)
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

    fun runCommand(cmd: Array<String>): List<String>? {
        return try {
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return null
            }
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, cmd, null, null) as Process
            val lines = process.inputStream.bufferedReader().readLines()
            process.waitFor()
            lines
        } catch (_: Exception) {
            null
        }
    }
}
