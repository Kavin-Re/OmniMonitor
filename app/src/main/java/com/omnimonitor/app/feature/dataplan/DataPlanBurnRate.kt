package com.omnimonitor.app.feature.dataplan

import kotlin.math.roundToInt

data class DataPlanForecast(
    val burnRateMbPerDay: Float,
    val projected30DayMb: Long,
    /** Days until the rest of the quota is used, or null when almost nothing is used. */
    val daysRemainingAtRate: Int?
)

object DataPlanBurnRate {
    /** The rate comes from the last 24 hours. What is left comes from the whole billing cycle. */
    fun compute(mobileBytes24h: Long, quotaMb: Long, cycleBytes: Long = 0L): DataPlanForecast {
        val mbPerDay = (mobileBytes24h / BYTES_PER_MB).toFloat()
        val leftMb = (quotaMb - cycleBytes / BYTES_PER_MB).coerceAtLeast(0.0)
        return DataPlanForecast(
            burnRateMbPerDay = mbPerDay,
            projected30DayMb = (mbPerDay * 30f).toLong(),
            daysRemainingAtRate = if (mbPerDay > 1f) (leftMb / mbPerDay).roundToInt() else null
        )
    }

    fun usedShare(cycleBytes: Long, quotaMb: Long): Float =
        if (quotaMb <= 0L) 0f else (cycleBytes / BYTES_PER_MB / quotaMb).toFloat()

    private const val BYTES_PER_MB = 1024.0 * 1024.0
}
