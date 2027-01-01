package com.omnimonitor.app.telemetry.battery

import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import java.util.Locale
import kotlin.math.abs

data class BatteryAnalyticsSnapshot(
    /** Of the time since the phone was last plugged in or unplugged. Null while there is too little to measure. */
    val ratePercentPerHour: Float? = null,
    val etaSummary: String = BatteryAnalytics.STILL_MEASURING,
    val dischargeWindowSummary: String = BatteryAnalytics.STILL_MEASURING,
    val sampleCount: Int = 0
)

/** A stretch of time in which the phone only charged or only drained, measured without a break. */
data class BatterySegment(val samples: List<BatterySampleEntity>) {
    val isCharging: Boolean get() = samples.last().isCharging
    val spanMs: Long get() = samples.last().elapsedRealtimeMs - samples.first().elapsedRealtimeMs
    private val isLongEnough get() = samples.size >= MIN_SAMPLES && spanMs >= MIN_SPAN_MS

    /** Least squares over all samples, so one odd reading at either end does not decide the result. */
    fun percentPerHour(): Double? {
        if (!isLongEnough) return null
        val hours = samples.map { (it.elapsedRealtimeMs - samples.first().elapsedRealtimeMs) / 3_600_000.0 }
        val meanHour = hours.average()
        val meanLevel = samples.map { it.levelPercent }.average()
        val spread = hours.sumOf { (it - meanHour) * (it - meanHour) }
        if (spread == 0.0) return null
        return hours.indices.sumOf { (hours[it] - meanHour) * (samples[it].levelPercent - meanLevel) } / spread
    }

    companion object {
        const val MIN_SAMPLES = 4
        const val MIN_SPAN_MS = 20 * 60_000L
    }
}

object BatterySegments {
    /** The worker measures every 15 minutes. After a longer silence nobody knows what the phone did. */
    const val LONGEST_GAP_MS = 45 * 60_000L

    /** Oldest first. Uses powered-on time, so a changed clock makes no difference. */
    fun split(samples: List<BatterySampleEntity>): List<BatterySegment> {
        val segments = mutableListOf<MutableList<BatterySampleEntity>>()
        for (sample in samples.sortedWith(compareBy({ it.timestampUtc }, { it.id }))) {
            val last = segments.lastOrNull()?.last()
            val continues = last != null && last.isCharging == sample.isCharging && last.bootId == sample.bootId &&
                sample.elapsedRealtimeMs - last.elapsedRealtimeMs in 0..LONGEST_GAP_MS
            if (continues) segments.last() += sample else segments += mutableListOf(sample)
        }
        return segments.map(::BatterySegment)
    }
}

object BatteryAnalytics {
    const val STILL_MEASURING = "Still measuring"

    /** Above this level phones charge ever more slowly, so the rate so far says nothing about the rest. */
    private const val CHARGING_SLOWS_AT = 80

    /** Less than this is within what the whole percent steps can show. */
    private const val STEADY_PER_HOUR = 0.5

    fun compute(samples: List<BatterySampleEntity>, currentLevel: Int, isCharging: Boolean): BatteryAnalyticsSnapshot {
        val segments = BatterySegments.split(samples)
        val current = segments.lastOrNull()?.takeIf { it.isCharging == isCharging }
        val rate = current?.percentPerHour()
        val level = currentLevel.coerceIn(0, 100)
        return BatteryAnalyticsSnapshot(
            ratePercentPerHour = rate?.toFloat(),
            etaSummary = eta(level, isCharging, rate),
            dischargeWindowSummary = lastDischarge(segments),
            sampleCount = current?.samples?.size ?: 0
        )
    }

    private fun eta(level: Int, isCharging: Boolean, rate: Double?): String = when {
        isCharging && level >= 100 -> "Full"
        isCharging && level > CHARGING_SLOWS_AT -> "Charging slows down above $CHARGING_SLOWS_AT%"
        rate == null -> STILL_MEASURING
        abs(rate) < STEADY_PER_HOUR -> "Steady (<0.5%/hr)"
        isCharging && rate > 0 -> String.format(Locale.US, "~%.1fh to 100%%", (100 - level) / rate)
        !isCharging && rate < 0 -> String.format(Locale.US, "~%.1fh remaining", level / -rate)
        else -> STILL_MEASURING
    }

    private fun lastDischarge(segments: List<BatterySegment>): String {
        val segment = segments.lastOrNull { !it.isCharging && it.percentPerHour() != null } ?: return STILL_MEASURING
        return String.format(Locale.US, "%.1f %%/hr over %.1f h", segment.percentPerHour(), segment.spanMs / 3_600_000.0)
    }
}
