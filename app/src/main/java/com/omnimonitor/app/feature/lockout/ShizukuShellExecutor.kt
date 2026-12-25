package com.omnimonitor.app.feature.lockout

import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

object ShizukuShellExecutor : ShellCommandExecutor {
    fun isShizukuAvailable(): Boolean {
        return runCatching {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    override fun run(command: String): Pair<Int, String> {
        if (!isShizukuAvailable()) {
            return -1 to "Shizuku not available or permission not granted"
        }
        var process: Process? = null
        return runCatching {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val proc = process!!
            val finished = proc.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return -1 to "Shizuku command timed out"
            }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val err = proc.errorStream.bufferedReader().use { it.readText() }
            proc.exitValue() to (out + err).trim()
        }.getOrElse {
            -1 to (it.message ?: "Shizuku execution failed")
        }.also {
            runCatching { process?.destroy() }
        }
    }
}
