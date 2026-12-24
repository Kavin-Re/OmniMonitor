package com.omnimonitor.app.feature.lockout

import rikka.shizuku.Shizuku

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
        return runCatching {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val out = process.inputStream.bufferedReader().readText()
            val err = process.errorStream.bufferedReader().readText()
            val exit = process.waitFor()
            exit to (out + err).trim()
        }.getOrElse {
            -1 to (it.message ?: "Shizuku execution failed")
        }
    }
}
