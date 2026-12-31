package com.omnimonitor.sentinel

import android.content.Context
import android.content.SharedPreferences
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor

/** Finds silent text messages in the radio log. Each log line counts once, also when a later read returns it again. */
class SilentSmsLog(private val prefs: SharedPreferences, private val run: (String) -> Pair<Int, String>) {
    /** [onNew] gets the number of new messages. They are remembered only after it returns. */
    suspend fun check(onNew: suspend (Int) -> Unit) {
        val since = prefs.getString("last_time", null)?.takeIf { TIME.matches(it) }
        val command = "logcat -d -b radio -v epoch ${since?.let { "-T $it " }.orEmpty()}| grep -iE 'short message type 0|InboundSmsHandler.*type 0'"
        val (exitCode, output) = run(command)
        if (exitCode == 1) return // grep found nothing.
        check(exitCode == 0) { "The radio log could not be read: ${output.take(100)}" }
        val seen = prefs.getStringSet("last_lines", emptySet()).orEmpty()
        val hits = output.lineSequence().map { it.trim() }.mapNotNull { line -> LINE.find(line)?.let { it.groupValues[1] to line } }.toList()
        val fresh = hits.filter { it.second !in seen }
        if (fresh.isEmpty()) return
        onNew(fresh.size)
        val last = hits.maxBy { it.first.toBigDecimal() }.first
        prefs.edit().putString("last_time", last).putStringSet("last_lines", hits.filter { it.first == last }.map { it.second }.toSet()).apply()
    }

    companion object {
        private val TIME = Regex("""\d+\.\d+""")
        private val LINE = Regex("""^(\d+\.\d+)\s""")

        /** Null without Shizuku, because Android hides the radio log from apps. */
        fun of(context: Context): SilentSmsLog? = if (!ShizukuShellExecutor.isShizukuAvailable()) null else {
            SilentSmsLog(context.getSharedPreferences("omnisentinel_silent_sms", Context.MODE_PRIVATE), ShizukuShellExecutor::run)
        }
    }
}
