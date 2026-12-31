package com.omnimonitor.app.core.shizuku

import android.content.pm.PackageManager
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import rikka.shizuku.Shizuku

/** How a privileged command ended. [exitCode] is -1 when there is none. */
data class PrivilegedResult(
    val status: Status,
    val exitCode: Int = -1,
    val stdout: String = "",
    val stderr: String = ""
) {
    enum class Status { OK, FAILED, TIMED_OUT, DENIED }

    val ok: Boolean get() = status == Status.OK
    val combined: String get() = (stdout + if (stderr.isNotEmpty()) "\n$stderr" else "").trim()
}

/** The one place that starts commands as root or through Shizuku. */
object PrivilegedRunner {
    private const val EXIT_ACCESS_DENIED = 13

    fun root(command: String): PrivilegedResult {
        val result = run { ProcessBuilder("su", "-c", command).start() }
        // Magisk ends this way when the user refuses. A command that lacks access names itself first.
        val refused = result.exitCode == EXIT_ACCESS_DENIED && result.stderr.trim().equals("Permission denied", ignoreCase = true)
        return if (refused) result.copy(status = PrivilegedResult.Status.DENIED) else result
    }

    fun shizuku(vararg command: String): PrivilegedResult {
        if (!isShizukuReady()) {
            return PrivilegedResult(
                PrivilegedResult.Status.DENIED, stderr = "Shizuku not available or permission not granted"
            )
        }
        return run {
            // newProcess is hidden. The R8 rules of every app keep it by name.
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
            )
            method.isAccessible = true
            method.invoke(null, command, null, null) as Process
        }
    }

    fun isShizukuReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    internal fun run(
        timeoutMs: Long = BoundedProcess.DEFAULT_TIMEOUT_MS,
        maxChars: Int = BoundedProcess.MAX_CHARS,
        start: () -> Process
    ): PrivilegedResult {
        var process: Process? = null
        return try {
            process = start()
            val r = BoundedProcess.await(process, timeoutMs, maxChars)
            val status = when {
                r.timedOut -> PrivilegedResult.Status.TIMED_OUT
                r.exitCode == 0 -> PrivilegedResult.Status.OK
                else -> PrivilegedResult.Status.FAILED
            }
            PrivilegedResult(status, r.exitCode, r.stdout, r.stderr)
        } catch (e: Exception) {
            val cause = if (e is InvocationTargetException) e.targetException else e
            val status = if (cause is IOException || cause is SecurityException) {
                PrivilegedResult.Status.DENIED
            } else {
                PrivilegedResult.Status.FAILED
            }
            PrivilegedResult(status, stderr = cause.message ?: "The command could not be started")
        } finally {
            runCatching { process?.destroy() }
        }
    }
}
