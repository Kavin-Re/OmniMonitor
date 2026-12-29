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

object TrustedTimeClock {
    private const val TAMPER_SKEW_THRESHOLD_MS = 60_000L

    fun isAutoTimeEnabled(context: Context): Boolean = runCatching {
        val autoTime = Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 1) == 1
        val autoZone = Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME_ZONE, 1) == 1
        autoTime && autoZone
    }.getOrDefault(true)

    fun now(
        anchor: MonotonicTimeAnchor? = null,
        currentBootId: String = "",
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        wallClockUtcMs: Long = System.currentTimeMillis(),
        context: Context? = null
    ): TrustedTimeReading {
        val autoTimeOk = context?.let { isAutoTimeEnabled(it) } ?: true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val netClock = SystemClock.currentNetworkTimeClock()
                val netUtc = netClock.millis()
                val tamper = kotlin.math.abs(wallClockUtcMs - netUtc) > TAMPER_SKEW_THRESHOLD_MS || !autoTimeOk
                return TrustedTimeReading(
                    trustedUtcMs = netUtc,
                    isNetworkSynced = true,
                    clockTamperSuspected = tamper
                )
            } catch (_: Throwable) {
                // Network time not yet synced; fall back to monotonic anchor
            }
        }
        val base = fromAnchor(anchor, currentBootId, elapsedRealtimeMs, wallClockUtcMs)
        return if (!autoTimeOk && !base.clockTamperSuspected) {
            base.copy(clockTamperSuspected = true)
        } else {
            base
        }
    }

    fun fromAnchor(
        anchor: MonotonicTimeAnchor?,
        currentBootId: String,
        elapsedRealtimeMs: Long,
        wallClockUtcMs: Long
    ): TrustedTimeReading {
        if (anchor != null && anchor.anchorBootId == currentBootId && elapsedRealtimeMs >= anchor.anchorElapsedMs) {
            val projectedUtc = anchor.anchorUtcMs + (elapsedRealtimeMs - anchor.anchorElapsedMs)
            val tamper = kotlin.math.abs(wallClockUtcMs - projectedUtc) > TAMPER_SKEW_THRESHOLD_MS
            return TrustedTimeReading(
                trustedUtcMs = maxOf(projectedUtc, wallClockUtcMs.coerceAtMost(projectedUtc + TAMPER_SKEW_THRESHOLD_MS)),
                isNetworkSynced = false,
                clockTamperSuspected = tamper
            )
        }
        return TrustedTimeReading(
            trustedUtcMs = wallClockUtcMs,
            isNetworkSynced = false,
            clockTamperSuspected = false
        )
    }
}
