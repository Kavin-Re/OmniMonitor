package com.omnimonitor.app.core.timeline

import com.omnimonitor.app.core.database.entity.DeviceEventEntity

data class WindowMetricsSummary(
    val label: String,
    val totalEvents: Int,
    val batteryEvents: Int,
    val networkEvents: Int,
    val hotspotEvents: Int,
    val notificationEvents: Int,
    val screenOnEvents: Int
)

data class WindowComparison(
    val windowA: WindowMetricsSummary,
    val windowB: WindowMetricsSummary,
    val deltaEvents: Int,
    val deltaNotifications: Int,
    val deltaScreenOns: Int
)

object TimelineComparisonEngine {
    fun summarize(label: String, events: List<DeviceEventEntity>): WindowMetricsSummary {
        return WindowMetricsSummary(
            label = label,
            totalEvents = events.size,
            batteryEvents = events.count { it.eventType.contains("BATTERY", ignoreCase = true) || it.eventType.contains("CHARGE", ignoreCase = true) },
            networkEvents = events.count { it.eventType.contains("NET", ignoreCase = true) || it.eventType.contains("WIFI", ignoreCase = true) },
            hotspotEvents = events.count { it.eventType.contains("HOTSPOT", ignoreCase = true) },
            notificationEvents = events.count { it.eventType.contains("NOTIF", ignoreCase = true) },
            screenOnEvents = events.count { it.eventType.contains("SCREEN_ON", ignoreCase = true) || it.eventType.contains("UNLOCK", ignoreCase = true) }
        )
    }

    fun compare(
        labelA: String,
        eventsA: List<DeviceEventEntity>,
        labelB: String,
        eventsB: List<DeviceEventEntity>
    ): WindowComparison {
        val a = summarize(labelA, eventsA)
        val b = summarize(labelB, eventsB)
        return WindowComparison(
            windowA = a,
            windowB = b,
            deltaEvents = b.totalEvents - a.totalEvents,
            deltaNotifications = b.notificationEvents - a.notificationEvents,
            deltaScreenOns = b.screenOnEvents - a.screenOnEvents
        )
    }

    fun askTimeline(query: String, events: List<DeviceEventEntity>): String {
        val q = query.trim().lowercase()
        if (events.isEmpty()) return "No recorded timeline events match this window."
        return when {
            "hotspot" in q -> {
                val hs = events.filter { it.eventType.contains("HOTSPOT", ignoreCase = true) }
                "Found ${hs.size} hotspot events. Latest: ${hs.firstOrNull()?.summary ?: "None"}"
            }
            "notif" in q || "interrupt" in q -> {
                val notifs = events.filter { it.eventType.contains("NOTIF", ignoreCase = true) }
                "Recorded ${notifs.size} notification events across this window."
            }
            "battery" in q || "drain" in q || "charge" in q -> {
                val bat = events.filter { it.eventType.contains("BATTERY", ignoreCase = true) || it.eventType.contains("CHARGE", ignoreCase = true) }
                "Found ${bat.size} battery/charge events. Latest: ${bat.firstOrNull()?.summary ?: "None"}"
            }
            else -> {
                val topType = events.groupingBy { it.eventType }.eachCount().maxByOrNull { it.value }
                "Total ${events.size} events. Most frequent: ${topType?.key ?: "N/A"} (${topType?.value ?: 0}x)."
            }
        }
    }
}
