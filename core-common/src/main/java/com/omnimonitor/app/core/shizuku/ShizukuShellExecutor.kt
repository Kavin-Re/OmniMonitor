package com.omnimonitor.app.core.shizuku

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
            val result = BoundedProcess.await(process!!)
            if (result.timedOut) -1 to "Shizuku command timed out" else result.exitCode to result.combined
        }.getOrElse {
            -1 to (it.message ?: "Shizuku execution failed")
        }.also {
            runCatching { process?.destroy() }
        }
    }
}
