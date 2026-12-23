package com.omnimonitor.app.feature.dataplan

import kotlin.math.roundToInt

data class DataPlanForecast(
    val burnRateMbPerDay: Float,
    val projected30DayMb: Long,
    val daysRemainingAtRate: Int?
)

object DataPlanBurnRate {
    fun compute(mobileBytes24h: Long, quotaMb: Long): DataPlanForecast {
        val mbPerDay = (mobileBytes24h.toDouble() / (1024.0 * 1024.0)).toFloat()
        val projected30 = (mbPerDay * 30f).toLong()
        val daysLeft = if (mbPerDay > 1f) (quotaMb / mbPerDay).roundToInt() else null
        return DataPlanForecast(
            burnRateMbPerDay = mbPerDay,
            projected30DayMb = projected30,
            daysRemainingAtRate = daysLeft
        )
    }
}
