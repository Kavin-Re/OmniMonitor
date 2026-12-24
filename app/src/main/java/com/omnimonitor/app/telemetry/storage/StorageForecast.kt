package com.omnimonitor.app.telemetry.storage

import kotlin.math.roundToInt

data class StorageFullForecast(
    val freeBytes: Long,
    val growthMbPerDay: Float,
    val estimatedDaysToFull: Int?
)

object StorageForecast {
    fun compute(freeBytes: Long, recentGrowthMbPerDay: Float): StorageFullForecast {
        val days = if (recentGrowthMbPerDay > 1f) {
            val freeMb = freeBytes / (1024.0 * 1024.0)
            (freeMb / recentGrowthMbPerDay).roundToInt().coerceAtLeast(0)
        } else null
        return StorageFullForecast(
            freeBytes = freeBytes,
            growthMbPerDay = recentGrowthMbPerDay,
            estimatedDaysToFull = days
        )
    }
}
