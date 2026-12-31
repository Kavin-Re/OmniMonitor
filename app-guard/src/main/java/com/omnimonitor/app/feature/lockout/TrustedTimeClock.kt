package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings

data class TrustedTimeReading(
    val trustedUtcMs: Long,
    val isNetworkSynced: Boolean,
    val clockTamperSuspected: Boolean
)

data class MonotonicTimeAnchor(
    val anchorUtcMs: Long,
    val anchorElapsedMs: Long,
    val anchorBootId: String
)

/**
 * Time that a wall clock change cannot move. After a restart without network it continues from the last time it
 * knew, which can only be behind the real time, so a new daily cycle never starts early.
 */
object TrustedTimeClock {
    /** A restart takes minutes. A longer gap has to be confirmed by the network, a code or a signed command. */
    private const val MAX_UNCONFIRMED_RESTART_GAP_MS = 10 * 60_000L
    private const val ANCHOR_SAVE_INTERVAL_MS = 60_000L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var behindWallClock = false

    /** Lets [now] without a context use the saved anchor. Called once by the application. */
    fun install(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * The time to check authenticator codes and signed commands against. When the trusted time may be behind,
     * this is the wall clock: the secret, not the clock, is what a guesser is missing.
     */
    fun codeCheckTime(nowUtcMs: Long, wallClockUtcMs: Long = System.currentTimeMillis()): Long =
        if (behindWallClock) maxOf(nowUtcMs, wallClockUtcMs) else nowUtcMs

    /** A code or command that only the owner's other device can make proves that it is at least [provenUtcMs]. */
    fun confirmAtLeast(context: Context, provenUtcMs: Long, elapsedRealtimeMs: Long = SystemClock.elapsedRealtime()) {
        if (!behindWallClock) return
        if (provenUtcMs > now(context = context, elapsedRealtimeMs = elapsedRealtimeMs).trustedUtcMs) {
            saveAnchor(context, provenUtcMs, elapsedRealtimeMs, safeBootId(context))
        }
    }

    /** Before Android 13 there is no network clock to ask, so rely on the system keeping its own clock right. */
    private fun systemClockIsMaintained(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return false
        val autoTime = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 0) == 1
        }.getOrDefault(false)
        return autoTime && runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)
                ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrDefault(false)
    }

    private const val TAMPER_SKEW_THRESHOLD_MS = 60_000L
    private const val ANCHOR_PREFS = "omni_trusted_time_anchor"

    private fun safeBootId(context: Context): String {
        val count = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        }.getOrDefault(0)
        return "boot_$count"
    }

    private fun loadAnchor(context: Context): MonotonicTimeAnchor? {
        val prefs = context.getSharedPreferences(ANCHOR_PREFS, Context.MODE_PRIVATE)
        val utc = prefs.getLong("anchor_utc", 0L)
        val elapsed = prefs.getLong("anchor_elapsed", -1L)
        val boot = prefs.getString("anchor_boot", null) ?: return null
        if (utc <= 0L || elapsed < 0L) return null
        return MonotonicTimeAnchor(utc, elapsed, boot)
    }

    private fun saveAnchor(context: Context, utc: Long, elapsed: Long, bootId: String) {
        if (utc <= 0L || elapsed < 0L) return
        context.getSharedPreferences(ANCHOR_PREFS, Context.MODE_PRIVATE).edit()
            .putLong("anchor_utc", utc)
            .putLong("anchor_elapsed", elapsed)
            .putString("anchor_boot", bootId)
            .apply()
    }

    fun isAutoTimeEnabled(context: Context): Boolean = runCatching {
        val autoTime = Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 1) == 1
        val autoZone = Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME_ZONE, 1) == 1
        autoTime && autoZone
    }.getOrDefault(true)

    fun now(
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        wallClockUtcMs: Long = System.currentTimeMillis(),
        context: Context? = appContext
    ): TrustedTimeReading {
        val autoTimeOk = context?.let { isAutoTimeEnabled(it) } ?: true
        val bootId = context?.let { safeBootId(it) } ?: ""
        val networkUtc = networkUtcMs() ?: wallClockUtcMs.takeIf { context != null && systemClockIsMaintained(context) }
        if (networkUtc != null) {
            if (context != null) {
                // Asked several times a second, so the file is written only when it would say something new.
                val saved = loadAnchor(context)
                if (saved == null || saved.anchorBootId != bootId ||
                    elapsedRealtimeMs - saved.anchorElapsedMs !in 0 until ANCHOR_SAVE_INTERVAL_MS ||
                    kotlin.math.abs(project(saved, elapsedRealtimeMs) - networkUtc) > 1_000L
                ) {
                    saveAnchor(context, networkUtc, elapsedRealtimeMs, bootId)
                }
                behindWallClock = false
            }
            return TrustedTimeReading(
                trustedUtcMs = networkUtc,
                isNetworkSynced = true,
                clockTamperSuspected = kotlin.math.abs(wallClockUtcMs - networkUtc) > TAMPER_SKEW_THRESHOLD_MS || !autoTimeOk
            )
        }
        val anchor = context?.let { loadAnchor(it) }
        val base = fromAnchor(anchor, bootId, elapsedRealtimeMs, wallClockUtcMs)
        if (context != null) {
            behindWallClock = base.trustedUtcMs + TAMPER_SKEW_THRESHOLD_MS < wallClockUtcMs
            if (anchor == null || anchor.anchorBootId != bootId || elapsedRealtimeMs < anchor.anchorElapsedMs) {
                saveAnchor(context, base.trustedUtcMs, elapsedRealtimeMs, bootId)
            } else if (elapsedRealtimeMs - anchor.anchorElapsedMs >= ANCHOR_SAVE_INTERVAL_MS) {
                // Keeps the last known time fresh for the next restart. Uses elapsed time only, never the wall clock.
                saveAnchor(context, project(anchor, elapsedRealtimeMs), elapsedRealtimeMs, bootId)
            }
        }
        return if (autoTimeOk) base else base.copy(clockTamperSuspected = true)
    }

    private fun networkUtcMs(): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return try {
            SystemClock.currentNetworkTimeClock().millis()
        } catch (_: Throwable) {
            null // Not synced since the last restart.
        }
    }

    private fun project(anchor: MonotonicTimeAnchor, elapsedRealtimeMs: Long): Long =
        anchor.anchorUtcMs + (elapsedRealtimeMs - anchor.anchorElapsedMs)

    fun fromAnchor(
        anchor: MonotonicTimeAnchor?,
        currentBootId: String,
        elapsedRealtimeMs: Long,
        wallClockUtcMs: Long
    ): TrustedTimeReading {
        if (anchor == null) return TrustedTimeReading(wallClockUtcMs, isNetworkSynced = false, clockTamperSuspected = false)
        if (anchor.anchorBootId == currentBootId && elapsedRealtimeMs >= anchor.anchorElapsedMs) {
            val projectedUtc = project(anchor, elapsedRealtimeMs)
            return TrustedTimeReading(
                trustedUtcMs = maxOf(projectedUtc, wallClockUtcMs.coerceAtMost(projectedUtc + TAMPER_SKEW_THRESHOLD_MS)),
                isNetworkSynced = false,
                clockTamperSuspected = kotlin.math.abs(wallClockUtcMs - projectedUtc) > TAMPER_SKEW_THRESHOLD_MS
            )
        }
        // The phone restarted. At least the time since boot has passed since the last known time.
        val earliest = anchor.anchorUtcMs + elapsedRealtimeMs
        val plausible = wallClockUtcMs in (earliest - TAMPER_SKEW_THRESHOLD_MS)..(earliest + MAX_UNCONFIRMED_RESTART_GAP_MS)
        return TrustedTimeReading(
            trustedUtcMs = if (plausible) maxOf(wallClockUtcMs, earliest) else earliest,
            isNetworkSynced = false,
            clockTamperSuspected = !plausible
        )
    }
}
