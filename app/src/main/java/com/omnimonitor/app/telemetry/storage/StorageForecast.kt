package com.omnimonitor.app.telemetry.storage

import kotlin.math.roundToInt

data class StorageFullForecast(
    val freeBytes: Long,
    val growthMbPerDay: Float,
    val estimatedDaysToFull: Int?
)

object StorageForecast {
    fun compute(freeBytes: Long, recentGrowthMbPerDay: Float): StorageFullForecast {
        val safeFreeBytes = freeBytes.coerceAtLeast(0L)
        val days = if (recentGrowthMbPerDay.isFinite() && recentGrowthMbPerDay > 1f) {
            val freeMb = safeFreeBytes / (1024.0 * 1024.0)
            (freeMb / recentGrowthMbPerDay).roundToInt().coerceAtLeast(0)
        } else null
        return StorageFullForecast(
            freeBytes = safeFreeBytes,
            growthMbPerDay = if (recentGrowthMbPerDay.isFinite()) recentGrowthMbPerDay else 0f,
            estimatedDaysToFull = days
        )
    }
}
