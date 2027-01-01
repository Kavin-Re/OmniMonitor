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
    private const val FAST_DRAIN_PER_HOUR = 12f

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
        if (state.battery.temperatureCelsius >= 40f || state.battery.thermalStatus !in setOf("Nominal", "Light")) {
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
        if (quotaBytes > 0L && state.planMobileBytes >= (quotaBytes * 80L) / 100L) {
            add("#105", "Data Quota Warning", "WARN", "${FormatUtils.formatBytes(state.planMobileBytes)} used of ${state.dataPlanSettings.mobileQuotaMb} MB", 8)
        }
        // #106 Storage Headroom
        if (state.storage.totalBytes > 0L) {
            val isFewBytes = state.storage.freeBytes < 10L * 1024L * 1024L * 1024L
            val freePct = state.storage.freeBytes * 100L / state.storage.totalBytes
            if (isFewBytes || freePct <= 12L) {
                val detail = "${FormatUtils.formatBytes(state.storage.freeBytes)} ($freePct%) free of ${FormatUtils.formatBytes(state.storage.totalBytes)}"
                add("#106", "Low Storage Headroom", "WARN", detail, if (isFewBytes) 10 else 6)
            }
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
        // Only what the user can change. Nobody should lose points for what Android never gives to an app.
        val gaps = state.activeFailures.filter { it.code.userCanFix }
        if (gaps.isNotEmpty()) {
            add("#110", "Access Is Missing", "WARN", gaps.joinToString(". ") { it.message }, 5)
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
        // #114 Background vs Foreground Data Ratio
        val totalAppNet = state.network.topApps.sumOf { it.totalBytes }
        if (totalAppNet > 10L * 1024L * 1024L) {
            val bgBytes = state.network.topApps.sumOf { it.backgroundBytes }
            val ratio = (bgBytes.toDouble() / totalAppNet.toDouble())
            if (ratio > 0.45) {
                add("#114", "High Background Data Share", "INFO", "${(ratio * 100).toInt()}% of tracked app traffic occurred in background")
            }
        }
        // #115 Data Burn-Rate Days Left
        state.dataForecast?.let { forecast ->
            val days = forecast.daysUntilEmpty
            if (days != null && days < forecast.daysLeft) {
                add(
                    "#115", "Data Plan Ends Early", "WARN",
                    "On a usual day (${FormatUtils.formatBytes(forecast.medianBytesPerDay)}) the plan is used up in about $days days, " +
                        "and the cycle lasts ${forecast.daysLeft} more", 6
                )
            }
        }
        // #116 Charge Phase Watch
        if (state.chargePhase == com.omnimonitor.app.telemetry.battery.ChargePhase.THERMAL_THROTTLE) {
            add("#116", "Thermal Charge Throttling", "WARN", "Charging throttled at ${state.battery.temperatureCelsius}°C", 8)
        } else if (state.chargePhase == com.omnimonitor.app.telemetry.battery.ChargePhase.HOLD_FULL) {
            add("#116", "Hold-Full Trickle Charge", "INFO", "Device sitting at ${state.battery.levelPercent}% on charger")
        }
        // #117 Fast Battery Drain. Android does not tell apps which app used the battery.
        val rate = state.batteryAnalytics.ratePercentPerHour ?: 0f
        if (rate <= -FAST_DRAIN_PER_HOUR) {
            add("#117", "Fast Battery Drain", "INFO", String.format(java.util.Locale.US, "%.0f%% per hour since the phone was unplugged", -rate))
        }
        // #118 Wake Coincidence Burst
        if (state.wakeCoincidencesCount >= 10) {
            add("#118", "Wake Coincidence Burst", "INFO", "${state.wakeCoincidencesCount} screen-ons coincided with notifications")
        }
        // #120 Media/Thumbnail Bloat
        if (state.storageCleaner.duplicateGroups.size >= 5) {
            add("#120", "Duplicate File Bloat", "INFO", "${state.storageCleaner.duplicateGroups.size} duplicate groups detected")
        }
        // #121 Large File Clutter
        if (state.storageCleaner.largeFiles.size >= 8) {
            add("#121", "Large File Accumulation", "INFO", "${state.storageCleaner.largeFiles.size} files >=25 MB found in storage")
        }
        // #122 High-Frequency Notification Noise
        if (state.notifications.size >= 150) {
            add("#122", "High Notification Volume", "INFO", "${state.notifications.size} notifications captured in buffer")
        }
        // #123 Weak Wi-Fi Signal
        if (state.radio.activeTransport.contains("Wi-Fi", ignoreCase = true) && state.radio.wifiRssiDbm in -120..-82) {
            add("#123", "Weak Wi-Fi Signal", "WARN", "${state.radio.wifiRssiDbm} dBm increases radio battery drain", 5)
        }
        // #124 Private DNS Off/Disabled
        if (!state.radio.activeTransport.equals("Offline", ignoreCase = true) &&
            state.linkAndInterfaces.privateDnsServer.equals("Off", ignoreCase = true)
        ) {
            add("#124", "Private DNS Disabled", "INFO", "DNS queries are unencrypted on current network")
        }
        // #125 Active Firewall / DNS Blocklist
        if (state.firewall.isActive) {
            add("#125", "Local Firewall Active", "INFO", "${state.firewall.blockedPackages.size} app(s) isolated in local TUN")
        }
        // #126 High Foreground App Switching
        if (state.timelineSummary.screenUnlockCount >= 80) {
            add("#126", "Frequent Screen Unlocks", "INFO", "${state.timelineSummary.screenUnlockCount} unlocks recorded in window")
        }
        // #127 Deep Sleep Ratio Watch
        if (state.deepSleep.deepSleepPercent in 1f..35f) {
            add("#127", "Low Deep Sleep Ratio", "WARN", "Deep sleep at ${state.deepSleep.deepSleepPercent.toInt()}% — check wakelocks", 5)
        }
        // #128 Crash / LMK Exit Reasons
        if (state.exitReasons.size >= 5) {
            add("#128", "Recent Process Exits", "INFO", "${state.exitReasons.size} recorded app exit reasons")
        }
        // #129 Heavy Hotspot + Mobile Quota Combo
        if (tetherBytes >= 500_000_000L && quotaBytes > 0L && state.planMobileBytes >= quotaBytes / 2L) {
            add("#129", "Hotspot + Quota Pressure", "WARN", "Tethering is consuming limited mobile quota", 4)
        }
        // #130 GNSS Cold/Sparse Fix Watch
        val satVisible = state.gnss.satellites.size
        val satUsed = state.gnss.satellites.count { it.usedInFix }
        if (satVisible > 0 && satUsed == 0) {
            add("#130", "GNSS Searching", "INFO", "$satVisible satellites visible, 0 used in fix")
        }
        // #131 Bluetooth Scan Activity
        if (state.bluetoothRf.bleBeacons.size >= 15) {
            add("#131", "Dense BLE Environment", "INFO", "${state.bluetoothRf.bleBeacons.size} nearby BLE beacons observed")
        }
        // #132 ELF 16KB Alignment Watch
        val unaligned = state.elfReport?.unalignedLibs?.size ?: 0
        if (unaligned > 0) {
            add("#132", "16KB Page Alignment", "INFO", "$unaligned native libraries lack 16KB alignment")
        }

        // #113 Daily Health Score Summary, last because every rule above can lower the score
        add("#113", "Daily Device Health Score", "INFO", "Composite Score: $score / 100 (${list.size} active signals)")

        return IntelligenceReport(healthScore = score, insights = list)
    }
}
