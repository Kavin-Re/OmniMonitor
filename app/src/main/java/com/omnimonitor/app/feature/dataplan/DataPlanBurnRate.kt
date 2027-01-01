package com.omnimonitor.app.feature.dataplan

import com.omnimonitor.app.core.monitoring.PlanUsage
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Mobile data of each day of the billing cycle that is over, oldest first. */
data class DailyMobileUse(val cycleStart: LocalDate, val bytesPerDay: List<Long>) {
    val today: LocalDate get() = cycleStart.plusDays(bytesPerDay.size.toLong())
}

/** What the rest of the billing cycle will probably use. */
data class DataPlanForecast(
    val medianBytesPerDay: Long,
    /** At the end of the cycle, if every further day is like the median day, or like a quiet or a busy one. */
    val expectedBytes: Long,
    val lowBytes: Long,
    val highBytes: Long,
    /** Days of the cycle after today. */
    val daysLeft: Int,
    /** Days until the plan is used up on median days, or null when it lasts until the cycle ends. */
    val daysUntilEmpty: Int?
)

object DataPlanBurnRate {
    /** From the third day on. One or two days say nothing about a month. */
    const val MIN_FULL_DAYS = 2

    fun forecast(daily: DailyMobileUse?, usage: PlanUsage?, quotaMb: Long): DataPlanForecast? {
        val usedBytes = usage?.mobileBytes ?: return null
        if (daily == null || daily.cycleStart != usage.cycleStart || daily.bytesPerDay.size < MIN_FULL_DAYS) return null
        val sorted = daily.bytesPerDay.sorted()
        val usedToday = (usedBytes - sorted.sum()).coerceAtLeast(0L)
        val daysLeft = (ChronoUnit.DAYS.between(daily.today, daily.cycleStart.plusMonths(1)) - 1).coerceAtLeast(0L).toInt()
        fun atTheEnd(perDay: Long) = usedBytes + (perDay - usedToday).coerceAtLeast(0L) + perDay * daysLeft
        val median = percentile(sorted, 0.5)
        val leftBytes = quotaMb * BYTES_PER_MB - usedBytes
        return DataPlanForecast(
            medianBytesPerDay = median,
            expectedBytes = atTheEnd(median),
            lowBytes = atTheEnd(percentile(sorted, 0.25)),
            highBytes = atTheEnd(percentile(sorted, 0.75)),
            daysLeft = daysLeft,
            daysUntilEmpty = if (quotaMb > 0L && leftBytes > 0L && atTheEnd(median) > quotaMb * BYTES_PER_MB) {
                (leftBytes / median.coerceAtLeast(1L)).toInt()
            } else null
        )
    }

    /** Between two days the value in proportion, as spreadsheets do it. */
    internal fun percentile(sorted: List<Long>, share: Double): Long {
        val at = (sorted.size - 1) * share
        val below = sorted[at.toInt()]
        val above = sorted[minOf(at.toInt() + 1, sorted.lastIndex)]
        return below + ((above - below) * (at - at.toInt())).toLong()
    }

    fun usedShare(cycleBytes: Long, quotaMb: Long): Float =
        if (quotaMb <= 0L) 0f else (cycleBytes.toDouble() / BYTES_PER_MB / quotaMb).toFloat()

    private const val BYTES_PER_MB = 1024L * 1024L
}
