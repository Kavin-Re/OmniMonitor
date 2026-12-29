package com.omnimonitor.app.core.shizuku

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
            runCatching { proc.outputStream.close() }
            val errBuf = StringBuilder()
            val errThread = Thread {
                runCatching {
                    proc.errorStream.bufferedReader().use { r ->
                        val buf = CharArray(4096)
                        while (errBuf.length < 32_768) {
                            val n = r.read(buf)
                            if (n <= 0) break
                            errBuf.append(buf, 0, n)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val outBuf = StringBuilder()
            runCatching {
                proc.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(8192)
                    while (outBuf.length < 262_144) {
                        val n = r.read(buf)
                        if (n <= 0) break
                        outBuf.append(buf, 0, n)
                    }
                }
            }
            val finished = proc.waitFor(8, TimeUnit.SECONDS)
            runCatching { errThread.join(300) }
            if (!finished) {
                proc.destroyForcibly()
                return -1 to "Shizuku command timed out"
            }
            proc.exitValue() to (outBuf.toString() + if (errBuf.isNotEmpty()) "\n$errBuf" else "").trim()
        }.getOrElse {
            -1 to (it.message ?: "Shizuku execution failed")
        }.also {
            runCatching { process?.destroy() }
        }
    }
}
