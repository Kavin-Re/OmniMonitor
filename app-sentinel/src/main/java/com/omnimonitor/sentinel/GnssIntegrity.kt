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

/** The receiver gain, either one value per band (Android 13 and later) or one per satellite. */
data class GainReading(val levelsDb: List<Double>, val perBand: Boolean) {
    companion object {
        /** Older GPS chips fill only the values per satellite, also on new Android versions. */
        fun choose(perBand: List<Double>, perSatellite: List<Double>): GainReading =
            if (perBand.isNotEmpty()) GainReading(perBand, perBand = true) else GainReading(perSatellite, perBand = false)

        fun of(event: GnssMeasurementsEvent): GainReading {
            val perBand = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                event.gnssAutomaticGainControls.map { it.levelDb }
            } else {
                emptyList()
            }
            @Suppress("DEPRECATION")
            val perSatellite = event.measurements.mapNotNull { m -> m.automaticGainControlLevelDb.takeIf { m.hasAutomaticGainControlLevelDb() } }
            return choose(perBand, perSatellite)
        }
    }
}

/** The receiver gain that is normal for this phone. Chips differ, so it is learned for a week before it counts. */
class GainRange(private val prefs: SharedPreferences) {
    fun isAbnormal(reading: GainReading, nowMs: Long): Boolean {
        val gainDb = reading.levelsDb.average()
        // The two sources average over different things, so each has a normal range of its own.
        val sinceKey = if (reading.perBand) "since_per_band" else "since"
        val lowestKey = if (reading.perBand) "lowest_per_band" else "lowest"
        val since = prefs.getLong(sinceKey, 0L)
        val learned = since != 0L && nowMs - since >= 7 * FindingSink.DAY_MS
        if (learned) return gainDb < prefs.getFloat(lowestKey, 0f) - MARGIN_DB
        val lowest = if (since == 0L) gainDb.toFloat() else minOf(prefs.getFloat(lowestKey, 0f), gainDb.toFloat())
        prefs.edit().putLong(sinceKey, if (since == 0L) nowMs else since).putFloat(lowestKey, lowest).apply()
        return false
    }

    companion object {
        private const val MARGIN_DB = 6.0
        fun of(context: Context) = GainRange(context.getSharedPreferences("omnisentinel_gnss_gain", Context.MODE_PRIVATE))
    }
}

/**
 * Warns only when two different signs of a false GPS signal last for 30 seconds and [CONFIRM_READINGS] readings in a row.
 * One alone is common on a real sky. Between two fixes the receiver is off for up to [FIX_INTERVAL_MS], often after a
 * single reading, so that pause does not start the count again.
 */
class GnssWatch(private val normalGain: GainRange) {
    private var lastClockCount: Int? = null
    private var clockJumpedAtMs = Long.MIN_VALUE / 2
    private var lastReadingMs = 0L
    private var suspiciousSinceMs: Long? = null
    private var suspiciousReadings = 0

    fun onEvent(event: GnssMeasurementsEvent, nowMs: Long): GnssIntegrityResult = feed(
        cn0DbHz = event.measurements.map { it.cn0DbHz },
        gain = GainReading.of(event),
        clockCount = event.clock.hardwareClockDiscontinuityCount,
        nowMs = nowMs
    )

    fun feed(cn0DbHz: List<Double>, gain: GainReading, clockCount: Int, nowMs: Long): GnssIntegrityResult {
        val pause = nowMs - lastReadingMs
        if (pause > RESTART_GAP_MS) lastClockCount = null // GPS was off. Its clock may start again.
        if (pause > FORGET_GAP_MS) suspiciousSinceMs = null
        lastReadingMs = nowMs
        if (lastClockCount.let { it != null && it != clockCount }) clockJumpedAtMs = nowMs
        lastClockCount = clockCount

        val flat = cn0DbHz.size >= 4 && cn0DbHz.max() - cn0DbHz.min() < 1.2 && cn0DbHz.average() > 35.0
        val abnormalGain = gain.levelsDb.isNotEmpty() && normalGain.isAbnormal(gain, nowMs)
        val clockJump = nowMs - clockJumpedAtMs <= CLOCK_JUMP_COUNTS_MS
        val signs = listOfNotNull(
            "all satellites equally strong".takeIf { flat },
            "receiver gain far below normal".takeIf { abnormalGain },
            "GPS clock jumped".takeIf { clockJump }
        )
        if (signs.size < 2) suspiciousSinceMs = null else if (suspiciousSinceMs == null) suspiciousSinceMs = nowMs
        suspiciousReadings = when (suspiciousSinceMs) {
            null -> 0
            nowMs -> 1
            else -> suspiciousReadings + 1
        }
        val confirmed = suspiciousReadings >= CONFIRM_READINGS && suspiciousSinceMs?.let { nowMs - it >= CONFIRM_MS } == true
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
        /** How often the monitor asks for a position. */
        const val FIX_INTERVAL_MS = 120_000L
        private const val RESTART_GAP_MS = 20_000L

        /** Two fixes that found no satellites in between. */
        private const val FORGET_GAP_MS = 3 * FIX_INTERVAL_MS
        private const val CONFIRM_READINGS = 3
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
