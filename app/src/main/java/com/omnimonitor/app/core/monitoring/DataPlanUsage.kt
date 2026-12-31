package com.omnimonitor.app.core.monitoring

import com.omnimonitor.app.core.datastore.DataPlanSettings
import java.time.LocalDate
import java.time.ZonedDateTime

/** Bytes used since the billing cycle began. A value is null when Android did not let us measure it. */
data class PlanUsage(val cycleStart: LocalDate, val mobileBytes: Long?, val wifiBytes: Long?)

object DataPlan {
    fun cycleStart(now: ZonedDateTime, startDay: Int): LocalDate {
        val day = startDay.coerceIn(1, 28)
        val today = now.toLocalDate()
        return if (today.dayOfMonth >= day) today.withDayOfMonth(day) else today.minusMonths(1).withDayOfMonth(day)
    }

    fun percentUsed(mobileBytes: Long, plan: DataPlanSettings): Int {
        val quota = plan.mobileQuotaMb * 1024L * 1024L
        return if (quota <= 0L) 0 else ((mobileBytes.toDouble() / quota) * 100).toInt()
    }

    /** The threshold to warn about now, or null. Each one is announced once per cycle. */
    fun warningDue(percent: Int, plan: DataPlanSettings, cycleStart: LocalDate, warnAt80: Boolean = plan.warnAt80Percent): Int? {
        val alreadyWarned = if (plan.lastWarnedCycleKey == cycleStart.toString()) plan.lastWarnedCyclePercent else 0
        return when {
            percent >= 100 && plan.warnAt100Percent -> 100
            percent >= 80 && warnAt80 -> 80
            else -> 0
        }.takeIf { it > alreadyWarned }
    }
}
