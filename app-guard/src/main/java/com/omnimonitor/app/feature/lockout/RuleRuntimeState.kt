package com.omnimonitor.app.feature.lockout

import android.content.Context

/** How long the apps of one rule have been used in a row, and when they were last open. */
internal data class RuleRuntimeState(
    val sessionMs: Long = 0L,
    val lastActiveElapsedMs: Long = 0L,
    /** When this session began. It tells the sessions of one day apart, so each of them gets its own reminders. */
    val sessionStartUtc: Long = 0L
) {
    /** [startsAnew]: the last session is over, for example after a pause that was long enough. */
    fun plus(deltaMs: Long, startsAnew: Boolean, nowElapsedMs: Long, nowUtc: Long) = RuleRuntimeState(
        sessionMs = if (startsAnew) 0L else sessionMs + deltaMs,
        lastActiveElapsedMs = nowElapsedMs,
        sessionStartUtc = if (startsAnew || sessionStartUtc == 0L) nowUtc else sessionStartUtc
    )

    fun gapMs(nowElapsedMs: Long): Long = if (lastActiveElapsedMs > 0L) nowElapsedMs - lastActiveElapsedMs else 0L
}

/** Keeps a [RuleRuntimeState] for each rule, so that one rule never ends or extends the session of another. */
internal object RuleRuntimeStore {
    private const val PREFS = "omnimonitor_rule_runtime"
    private const val KEY_BOOT_COUNT = "boot_count"
    private const val SESSION = "session:"
    private const val LAST_ACTIVE = "last_active:"
    private const val SESSION_START = "session_start:"

    /** Elapsed time starts again at 0 when the phone restarts, so states from an earlier start are dropped. */
    fun load(context: Context, nowElapsedMs: Long): Map<String, RuleRuntimeState> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_BOOT_COUNT, -1) != SharedAppSessionManager.safeBootCount(context)) return emptyMap()
        return prefs.all.keys.filter { it.startsWith(LAST_ACTIVE) }.map { it.removePrefix(LAST_ACTIVE) }
            .associateWith { RuleRuntimeState(
                    prefs.getLong(SESSION + it, 0L), prefs.getLong(LAST_ACTIVE + it, 0L), prefs.getLong(SESSION_START + it, 0L)
                ) }
            .filterValues { it.lastActiveElapsedMs <= nowElapsedMs }
    }

    fun save(context: Context, states: Map<String, RuleRuntimeState>) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear()
            .putInt(KEY_BOOT_COUNT, SharedAppSessionManager.safeBootCount(context))
        for ((ruleId, state) in states) {
            edit.putLong(SESSION + ruleId, state.sessionMs).putLong(LAST_ACTIVE + ruleId, state.lastActiveElapsedMs)
                .putLong(SESSION_START + ruleId, state.sessionStartUtc)
        }
        edit.apply()
    }
}
