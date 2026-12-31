package com.omnimonitor.sentinel

import android.content.Context
import android.content.SharedPreferences
import android.location.GnssMeasurementsEvent
import android.location.Location
import android.os.Build

data class GnssIntegrityResult(
    val isMockLocation: Boolean,
    val agcCn0Anomaly: Boolean,
    val clockJumpAnomaly: Boolean,
    val summary: String,
    val severity: SurveillanceSeverity
)

/** The receiver gain that is normal for this phone. Chips differ, so it is learned for a week before it counts. */
class GainRange(private val prefs: SharedPreferences) {
    fun isAbnormal(gainDb: Double, nowMs: Long): Boolean {
        val since = prefs.getLong("since", 0L)
        val learned = since != 0L && nowMs - since >= 7 * FindingSink.DAY_MS
        if (learned) return gainDb < prefs.getFloat("lowest", 0f) - MARGIN_DB
        val lowest = if (since == 0L) gainDb.toFloat() else minOf(prefs.getFloat("lowest", 0f), gainDb.toFloat())
        prefs.edit().putLong("since", if (since == 0L) nowMs else since).putFloat("lowest", lowest).apply()
        return false
    }

    companion object {
        private const val MARGIN_DB = 6.0
        fun of(context: Context) = GainRange(context.getSharedPreferences("omnisentinel_gnss_gain", Context.MODE_PRIVATE))
    }
}

/** Warns only when two different signs of a false GPS signal last for 30 seconds. One alone is common on a real sky. */
class GnssWatch(private val gain: GainRange) {
    private var lastClockCount: Int? = null
    private var clockJumpedAtMs = Long.MIN_VALUE / 2
    private var lastReadingMs = 0L
    private var suspiciousSinceMs: Long? = null

    fun onEvent(event: GnssMeasurementsEvent, nowMs: Long): GnssIntegrityResult = feed(
        cn0DbHz = event.measurements.map { it.cn0DbHz },
        gainDb = event.measurements.mapNotNull { m -> m.automaticGainControlLevelDb.takeIf { m.hasAutomaticGainControlLevelDb() } },
        clockCount = event.clock.hardwareClockDiscontinuityCount,
        nowMs = nowMs
    )

    fun feed(cn0DbHz: List<Double>, gainDb: List<Double>, clockCount: Int, nowMs: Long): GnssIntegrityResult {
        if (nowMs - lastReadingMs > RESTART_GAP_MS) { // GPS was off. Its clock may start again.
            lastClockCount = null
            suspiciousSinceMs = null
        }
        lastReadingMs = nowMs
        if (lastClockCount.let { it != null && it != clockCount }) clockJumpedAtMs = nowMs
        lastClockCount = clockCount

        val flat = cn0DbHz.size >= 4 && cn0DbHz.max() - cn0DbHz.min() < 1.2 && cn0DbHz.average() > 35.0
        val abnormalGain = gainDb.isNotEmpty() && gain.isAbnormal(gainDb.average(), nowMs)
        val clockJump = nowMs - clockJumpedAtMs <= CLOCK_JUMP_COUNTS_MS
        val signs = listOfNotNull(
            "all satellites equally strong".takeIf { flat },
            "receiver gain far below normal".takeIf { abnormalGain },
            "GPS clock jumped".takeIf { clockJump }
        )
        if (signs.size < 2) suspiciousSinceMs = null else if (suspiciousSinceMs == null) suspiciousSinceMs = nowMs
        val confirmed = suspiciousSinceMs?.let { nowMs - it >= CONFIRM_MS } == true
        return GnssIntegrityResult(
            isMockLocation = false,
            agcCn0Anomaly = confirmed && (flat || abnormalGain),
            clockJumpAnomaly = confirmed && clockJump,
            summary = if (confirmed) "Possible false GPS signal: ${signs.joinToString(", ")}" else "GPS signals look normal",
            severity = if (confirmed) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.INFO
        )
    }

    companion object {
        const val SAMPLE_MS = 5_000L
        private const val RESTART_GAP_MS = 20_000L
        private const val CONFIRM_MS = 30_000L
        private const val CLOCK_JUMP_COUNTS_MS = 60_000L

        fun isLocationMock(location: Location): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
    }
}
