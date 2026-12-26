package com.omnimonitor.app.core.intelligence

import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.database.entity.IntelligenceInsightEntity
import com.omnimonitor.app.core.timeline.TimeUtils

data class NextBestAction(
    val label: String,
    val route: String,
    val soWhat: String
)

data class IntelligenceReport(
    val healthScore: Int,
    val insights: List<IntelligenceInsightEntity>
)

/**
 * Evaluates cross-category rules #101-#113 from live & Room-persisted telemetry.
 */
object IntelligenceEngine {
    fun actionFor(ruleId: String): NextBestAction = when (ruleId) {
        "#101" -> NextBestAction("Check Battery", "battery", "Sustained heat accelerates cell wear.")
        "#102" -> NextBestAction("View Charging", "battery", "Cable or adapter may be limiting wattage.")
        "#103" -> NextBestAction("Battery Guard", "battery", "Unplugging near 80% extends battery lifespan.")
        "#104" -> NextBestAction("Inspect Hotspot", "hotspot", "Tethering traffic is eating into your quota.")
        "#105" -> NextBestAction("Open Data Plan", "dataplan", "Approaching your cycle limit — consider Data Saver.")
        "#106" -> NextBestAction("Clean Storage", "storage", "Low headroom can slow down app installs & updates.")
        "#107" -> NextBestAction("Audit Privacy", "privacy", "Review permissions on sideloaded apps.")
        "#108", "#109" -> NextBestAction("Inspect Timeline", "timeline", "Check what woke the device or spiked activity.")
        "#110" -> NextBestAction("Open Settings", "settings", "Review capability gaps and permissions.")
        "#111" -> NextBestAction("Check Signal", "radio", "Review handoffs, DNS latency, and link quality.")
        "#112" -> NextBestAction("Check Memory", "cpu_ram", "Close heavy background apps to free RAM.")
        "#113" -> NextBestAction("Inspect Timeline", "timeline", "Review your overall daily device health.")
        else -> NextBestAction("Inspect Timeline", "timeline", "Review recent device events.")
    }
    fun evaluate(state: OmniUiState, nowUtc: Long = TimeUtils.nowUtcMs(), bootId: String = TimeUtils.bootId()): IntelligenceReport {
        val list = mutableListOf<IntelligenceInsightEntity>()
        var score = 100

        fun add(ruleId: String, title: String, severity: String, detail: String, penalty: Int = 0) {
            score = (score - penalty).coerceIn(0, 100)
            list += IntelligenceInsightEntity(
                ruleId = ruleId,
                title = title,
                severity = severity,
                detail = detail,
                timestampUtc = nowUtc,
                bootId = bootId
            )
        }

        // #101 Thermal-Battery Watch
        if (state.battery.temperatureCelsius >= 40f || state.battery.thermalStatus != "Nominal") {
            add("#101", "Thermal Elevation", "WARN", "${state.battery.temperatureCelsius}°C (${state.battery.thermalStatus})", 10)
        }
        // #102 Slow Charger Check
        if (state.battery.chargerQuality.startsWith("Slow")) {
            add("#102", "Slow USB Charging", "INFO", "${String.format("%.2f", state.battery.powerWatts)} W — check cable/adapter", 3)
        }
        // #103 Battery 80% Longevity Watch
        if (state.battery.statusLabel == "Charging" && state.battery.levelPercent >= 80) {
            add("#103", "80%+ Charge Threshold", "INFO", "Battery at ${state.battery.levelPercent}%; unplugging preserves cycle life")
        }
        // #104 Hotspot Heavy-Spend
        val tetherBytes = state.hotspot.tetheringBytes24h ?: 0L
        if (tetherBytes >= 1_073_741_824L) {
            add("#104", "Heavy Hotspot Usage", "INFO", "${FormatUtils.formatBytes(tetherBytes)} tethered in 24h")
        }
        // #105 Mobile Quota Pressure
        val quotaBytes = state.dataPlanSettings.mobileQuotaMb * 1024L * 1024L
        if (quotaBytes > 0L && state.network.mobileBytes24h >= (quotaBytes * 80L) / 100L) {
            add("#105", "Data Quota Warning", "WARN", "${FormatUtils.formatBytes(state.network.mobileBytes24h)} used of ${state.dataPlanSettings.mobileQuotaMb} MB", 8)
        }
        // #106 Storage Headroom
        if (state.storage.totalBytes > 0L && state.storage.freeBytes < 10L * 1024L * 1024L * 1024L) {
            add("#106", "Low Storage Headroom", "WARN", "${FormatUtils.formatBytes(state.storage.freeBytes)} free of ${FormatUtils.formatBytes(state.storage.totalBytes)}", 10)
        }
        // #107 Sideloaded High-Risk App Flag
        val riskySideloads = state.privacyReports.count {
            (it.installerSource == "Sideloaded" || it.installerSource == "Unknown / ADB") && it.dangerousPermissions.size >= 3
        }
        if (riskySideloads > 0) {
            add("#107", "Sideloaded High-Risk Apps", "WARN", "$riskySideloads sideloaded apps hold 3+ dangerous permissions", 8)
        }
        // #108 Notification-to-Unlock Pressure
        if (state.timelineSummary.notificationsFollowedByUnlock >= 5) {
            add("#108", "Frequent Notification Pickups", "INFO", "${state.timelineSummary.notificationsFollowedByUnlock} unlocks within 2m of notifications")
        }
        // #109 Screen-Time Habit Alert
        if (state.screenTime.totalScreenTimeMs >= 6L * 3_600_000L) {
            add("#109", "High 24h Screen Time", "INFO", "${FormatUtils.formatDuration(state.screenTime.totalScreenTimeMs)} foreground usage", 5)
        }
        // #110 Failure / Coverage Gap Detector
        if (state.activeFailures.isNotEmpty()) {
            add("#110", "Active Capability Gaps", "WARN", "${state.activeFailures.size} detector(s) flagged restrictions", 5)
        }
        // #111 Network Health Watch
        if (state.radio.internetHealth.summary.startsWith("Failed") || state.radio.internetHealth.summary.startsWith("Degraded")) {
            add("#111", "Internet Health Degraded", "WARN", state.radio.internetHealth.summary, 12)
        }
        // #112 RAM Pressure Watch
        val ramPct = if (state.cpuRam.totalRamBytes > 0L) {
            (state.cpuRam.usedRamBytes * 100L) / state.cpuRam.totalRamBytes
        } else 0L
        if (state.cpuRam.isLowMemory || ramPct >= 85L) {
            add("#112", "High Memory Pressure", "WARN", "RAM at $ramPct% (${FormatUtils.formatBytes(state.cpuRam.availableRamBytes)} free)", 10)
        }
        // #113 Daily Health Score Summary
        add("#113", "Daily Device Health Score", "INFO", "Composite Score: $score / 100 (${list.size} active signals)")

        return IntelligenceReport(healthScore = score, insights = list)
    }
}
