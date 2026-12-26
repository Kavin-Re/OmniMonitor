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
        var battery = 0
        var network = 0
        var hotspot = 0
        var notifications = 0
        var screenOns = 0
        for (event in events) {
            val type = event.eventType
            if (type.contains("BATTERY", ignoreCase = true) || type.contains("CHARGE", ignoreCase = true)) battery++
            if (type.contains("NET", ignoreCase = true) || type.contains("WIFI", ignoreCase = true)) network++
            if (type.contains("HOTSPOT", ignoreCase = true)) hotspot++
            if (type.contains("NOTIF", ignoreCase = true)) notifications++
            if ((type.equals("SCREEN", ignoreCase = true) && event.summary.contains("SCREEN_ON", ignoreCase = true)) ||
                type.contains("SCREEN_ON", ignoreCase = true) ||
                type.contains("UNLOCK", ignoreCase = true)
            ) screenOns++
        }
        return WindowMetricsSummary(
            label = label,
            totalEvents = events.size,
            batteryEvents = battery,
            networkEvents = network,
            hotspotEvents = hotspot,
            notificationEvents = notifications,
            screenOnEvents = screenOns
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
                val latest = hs.maxByOrNull { it.timestampUtc }
                "Found ${hs.size} hotspot events. Latest: ${latest?.summary ?: "None"}"
            }
            "notif" in q || "interrupt" in q -> {
                val notifs = events.filter { it.eventType.contains("NOTIF", ignoreCase = true) }
                "Recorded ${notifs.size} notification events across this window."
            }
            "battery" in q || "drain" in q || "charge" in q -> {
                val bat = events.filter { it.eventType.contains("BATTERY", ignoreCase = true) || it.eventType.contains("CHARGE", ignoreCase = true) }
                val latest = bat.maxByOrNull { it.timestampUtc }
                "Found ${bat.size} battery/charge events. Latest: ${latest?.summary ?: "None"}"
            }
            else -> {
                val topType = events.groupingBy { it.eventType }.eachCount().maxByOrNull { it.value }
                "Total ${events.size} events. Most frequent: ${topType?.key ?: "N/A"} (${topType?.value ?: 0}x)."
            }
        }
    }
}
