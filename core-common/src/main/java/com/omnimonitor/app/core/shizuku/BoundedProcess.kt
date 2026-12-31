package com.omnimonitor.app.core.shizuku

import java.io.InputStream
import java.util.concurrent.TimeUnit

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String, val timedOut: Boolean) {
    val combined: String get() = (stdout + if (stderr.isNotEmpty()) "\n$stderr" else "").trim()
}

/**
 * Runs a started process to its end without the two classic hangs: a child blocked on a full output pipe, and a
 * reader blocked on a child that never exits.
 */
object BoundedProcess {
    const val DEFAULT_TIMEOUT_MS = 8_000L
    private const val MAX_CHARS = 4 * 1024 * 1024

    fun await(process: Process, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ProcessResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        runCatching { process.outputStream.close() }
        val out = Drain(process.inputStream)
        val err = Drain(process.errorStream)
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) runCatching { process.destroyForcibly() }
        // A grandchild can keep the pipe open after the process ends, so the join is bounded too.
        val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(300L)
        val outText = out.finish(leftMs)
        val errText = err.finish(300L)
        val exit = if (finished) process.exitValue() else -1
        runCatching { process.destroy() }
        return ProcessResult(exit, outText, errText, timedOut = !finished)
    }

    private class Drain(private val stream: InputStream) {
        private val text = StringBuilder()
        private val thread = Thread {
            runCatching {
                val reader = stream.bufferedReader()
                val buffer = CharArray(8_192)
                while (true) {
                    val n = reader.read(buffer)
                    if (n < 0) break
                    // Keep reading past the cap so the child never blocks; only the text is dropped.
                    synchronized(text) { if (text.length < MAX_CHARS) text.append(buffer, 0, n) }
                }
            }
        }.apply { isDaemon = true; start() }

        fun finish(joinMs: Long): String {
            runCatching { thread.join(joinMs) }
            return synchronized(text) { text.toString() }
        }
    }
}
