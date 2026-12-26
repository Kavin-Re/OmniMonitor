package com.omnimonitor.app.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.MonitorCategory
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.core.intelligence.IntelligenceEngine
import androidx.compose.material3.TextButton
import com.omnimonitor.app.ui.components.BentoTile
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.HeroMetricCard
import com.omnimonitor.app.ui.components.ProChartPoint
import com.omnimonitor.app.ui.components.ProLineChart
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import com.omnimonitor.app.ui.theme.OmniMotion
import java.util.Locale

@Composable
fun TodayTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit,
    onOpenRoute: (String) -> Unit,
    onOpenSearch: () -> Unit = {}
) {
    val sem = LocalOmniSemanticColors.current
    val hotspotText = if (state.hotspot.tetheringAvailable && state.hotspot.tetheringBytes24h != null) {
        FormatUtils.formatBytes(state.hotspot.tetheringBytes24h)
    } else {
        "N/A"
    }
    val healthTone = when {
        state.healthScore >= 80 -> StatusTone.GOOD
        state.healthScore >= 55 -> StatusTone.WARNING
        else -> StatusTone.CRITICAL
    }
    val healthLabel = when {
        state.healthScore >= 80 -> "Healthy"
        state.healthScore >= 55 -> "Attention"
        else -> "Check Now"
    }

    // Build GlassWire-style scrubbable activity/throughput points from networkSpeedHistoryKb or timeline events
    val chartPoints = if (state.networkSpeedHistoryKb.isNotEmpty()) {
        state.networkSpeedHistoryKb.takeLast(20).mapIndexed { idx, kbps ->
            ProChartPoint(kbps, "T-${state.networkSpeedHistoryKb.takeLast(20).size - idx}")
        }
    } else {
        val grouped = state.timelineSummary.events
            .takeLast(24)
            .chunked(2)
            .mapIndexed { idx, chunk -> ProChartPoint(chunk.size.toFloat(), "W${idx + 1}") }
        grouped.ifEmpty { listOf(ProChartPoint(0f, "Now")) }
    }
    val chartUnit = if (state.networkSpeedHistoryKb.isNotEmpty()) "KB/s" else "events"
    val isTablet = LocalConfiguration.current.screenWidthDp >= 600

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = if (isTablet) 24.dp else 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Prominent Search / Command Palette Trigger
        item {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenSearch)
                    .semantics { contentDescription = "Open Command Palette search" },
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Search apps, tools, or jump (focus, mark, hud…)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Hero Health Ring Card
        item {
            val apiReadyCount = if (state.apiDiagnostics.isNotEmpty()) {
                state.apiDiagnostics.count { it.state == CapabilityState.AVAILABLE }
            } else {
                listOf(
                    state.capabilities.hasUsageStats,
                    state.capabilities.hasNotificationListener,
                    state.capabilities.hasAllFilesAccess,
                    state.capabilities.hasLocation,
                    state.capabilities.hasPhoneState,
                    state.capabilities.hasReadLogs
                ).count { it }
            }
            val apiTotalCount = if (state.apiDiagnostics.isNotEmpty()) state.apiDiagnostics.size else 6
            HeroMetricCard(
                title = "DEVICE HEALTH",
                value = "${state.healthScore} / 100",
                subtitle = "${state.activeFailures.size} active alerts • $apiReadyCount/$apiTotalCount APIs ready",
                pillText = healthLabel,
                pillTone = healthTone,
                onClick = { onOpenRoute("settings") },
                trailing = {
                    HealthRingGauge(score = state.healthScore, tone = healthTone)
                }
            )
        }

        // 2x2 Bento Grid (or 4-up row on tablets >= 600dp)
        item {
            if (isTablet) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    BentoTile(
                        title = "Screen Time",
                        value = if (state.screenTime.hasPermission) FormatUtils.formatDuration(state.screenTime.totalScreenTimeMs) else "Needs Access",
                        subtitle = "${state.timelineSummary.distinctAppsOpened.size} apps opened",
                        icon = Icons.Outlined.PhoneAndroid,
                        tone = if (state.screenTime.hasPermission) StatusTone.INFO else StatusTone.WARNING,
                        onClick = { onSelectCategory(MonitorCategory.SCREEN_TIME) },
                        modifier = Modifier.weight(1f)
                    )
                    BentoTile(
                        title = "Battery & ETA",
                        value = "${state.battery.levelPercent}%",
                        subtitle = "${String.format(Locale.US, "%.1fW", state.battery.powerWatts)} • ${state.batteryAnalytics.etaSummary}",
                        icon = Icons.Outlined.BatteryChargingFull,
                        tone = if (state.battery.levelPercent <= 20) StatusTone.CRITICAL else StatusTone.GOOD,
                        onClick = { onSelectCategory(MonitorCategory.BATTERY) },
                        modifier = Modifier.weight(1f)
                    )
                    BentoTile(
                        title = "Mobile / Hotspot",
                        value = FormatUtils.formatBytes(state.network.mobileBytes24h),
                        subtitle = "Hotspot: $hotspotText",
                        icon = Icons.Outlined.WifiTethering,
                        tone = if (state.hotspot.isApEnabled == true) StatusTone.WARNING else StatusTone.INFO,
                        onClick = { onOpenRoute("hotspot") },
                        modifier = Modifier.weight(1f)
                    )
                    BentoTile(
                        title = "Unlocks & Notifs",
                        value = "${state.timelineSummary.screenUnlockCount} / ${state.persistedNotifications.size}",
                        subtitle = "Tap for notifications",
                        icon = Icons.Outlined.Notifications,
                        tone = StatusTone.MUTED,
                        onClick = { onSelectCategory(MonitorCategory.NOTIFICATIONS) },
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        BentoTile(
                            title = "Screen Time",
                            value = if (state.screenTime.hasPermission) FormatUtils.formatDuration(state.screenTime.totalScreenTimeMs) else "Needs Access",
                            subtitle = "${state.timelineSummary.distinctAppsOpened.size} apps opened",
                            icon = Icons.Outlined.PhoneAndroid,
                            tone = if (state.screenTime.hasPermission) StatusTone.INFO else StatusTone.WARNING,
                            onClick = { onSelectCategory(MonitorCategory.SCREEN_TIME) },
                            modifier = Modifier.weight(1f)
                        )
                        BentoTile(
                            title = "Battery & ETA",
                            value = "${state.battery.levelPercent}%",
                            subtitle = "${String.format(Locale.US, "%.1fW", state.battery.powerWatts)} • ${state.batteryAnalytics.etaSummary}",
                            icon = Icons.Outlined.BatteryChargingFull,
                            tone = if (state.battery.levelPercent <= 20) StatusTone.CRITICAL else StatusTone.GOOD,
                            onClick = { onSelectCategory(MonitorCategory.BATTERY) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        BentoTile(
                            title = "Mobile / Hotspot",
                            value = FormatUtils.formatBytes(state.network.mobileBytes24h),
                            subtitle = "Hotspot: $hotspotText",
                            icon = Icons.Outlined.WifiTethering,
                            tone = if (state.hotspot.isApEnabled == true) StatusTone.WARNING else StatusTone.INFO,
                            onClick = { onOpenRoute("hotspot") },
                            modifier = Modifier.weight(1f)
                        )
                        BentoTile(
                            title = "Unlocks & Notifs",
                            value = "${state.timelineSummary.screenUnlockCount} / ${state.persistedNotifications.size}",
                            subtitle = "Tap for notifications",
                            icon = Icons.Outlined.Notifications,
                            tone = StatusTone.MUTED,
                            onClick = { onSelectCategory(MonitorCategory.NOTIFICATIONS) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // GlassWire-style Scrubbable Timeline Strip
        item {
            GroupedSection(title = "Live Activity Strip • Between X & Y") {
                ProLineChart(
                    points = chartPoints,
                    unit = chartUnit,
                    lineColor = sem.info,
                    modifier = Modifier.fillMaxWidth().height(130.dp)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenRoute("timeline") },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${state.timelineSummary.events.size} events • ${state.timelineSummary.hotspotEventsCount} hotspot",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    StatusPill(text = "Inspect Timeline →", tone = StatusTone.INFO)
                }
            }
        }

        // Pinned to Today
        val pinnedCategories = MonitorCategory.entries.filter { it.route in state.dataPlanSettings.pinnedRoutes }
        if (pinnedCategories.isNotEmpty()) {
            item {
                GroupedSection(title = "Pinned to Today") {
                    pinnedCategories.forEachIndexed { idx, category ->
                        if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        CompactCategoryRow(
                            category = category,
                            liveSummary = summaryFor(category, state),
                            onClick = { onSelectCategory(category) }
                        )
                    }
                }
            }
        }

        // Intelligence Signals
        if (state.intelligenceInsights.isNotEmpty()) {
            item {
                GroupedSection(title = "Intelligence Signals (#101–#113)") {
                    state.intelligenceInsights.forEachIndexed { idx, insight ->
                        if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        val tone = when (insight.severity.uppercase(Locale.US)) {
                            "CRITICAL", "HIGH" -> StatusTone.CRITICAL
                            "WARN", "WARNING", "MEDIUM" -> StatusTone.WARNING
                            else -> StatusTone.INFO
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${insight.ruleId} ${insight.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                StatusPill(text = insight.severity, tone = tone)
                            }
                            Text(
                                text = insight.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val nba = IntelligenceEngine.actionFor(insight.ruleId)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = nba.soWhat,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { onOpenRoute(nba.route) }) {
                                    Text("${nba.label} →")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthRingGauge(score: Int, tone: StatusTone) {
    val sem = LocalOmniSemanticColors.current
    val ringColor = when (tone) {
        StatusTone.GOOD -> sem.good
        StatusTone.WARNING -> sem.warning
        StatusTone.CRITICAL -> sem.critical
        else -> sem.info
    }
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val sweep by animateFloatAsState(
        targetValue = (score.coerceIn(0, 100) / 100f) * 360f,
        animationSpec = OmniMotion.spatialSpring,
        label = "healthRingSweep"
    )
    Box(
        modifier = Modifier
            .size(64.dp)
            .semantics { contentDescription = "Health score $score out of 100" },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
            drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
            drawArc(color = ringColor, startAngle = -90f, sweepAngle = sweep, useCenter = false, style = stroke)
        }
        Text(
            text = "$score",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun NetworkTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit,
    onOpenRoute: (String) -> Unit
) {
    val apSummary = when (state.hotspot.isApEnabled) {
        true -> "AP Active • ${state.hotspot.tetheringBytes24h?.let { FormatUtils.formatBytes(it) } ?: "Unavailable"}"
        false -> "AP Off • ${state.hotspotSessions.size} sessions"
        null -> "AP State OEM Restricted"
    }
    val isTablet = LocalConfiguration.current.screenWidthDp >= 600
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = if (isTablet) 24.dp else 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            HeroMetricCard(
                title = "LIVE THROUGHPUT",
                value = "↓ ${FormatUtils.formatBytesPerSec(state.network.rxBytesPerSec)}",
                subtitle = "↑ ${FormatUtils.formatBytesPerSec(state.network.txBytesPerSec)} • ${state.radio.activeTransport}",
                pillText = if (state.firewall.isActive) "VPN Guard On" else "Direct",
                pillTone = if (state.firewall.isActive) StatusTone.GOOD else StatusTone.MUTED,
                onClick = { onSelectCategory(MonitorCategory.NETWORK_DATA) }
            )
        }
        item {
            GroupedSection(title = "Connectivity & Quotas") {
                HubActionRow(
                    title = "Hotspot & Tethering",
                    subtitle = apSummary,
                    icon = Icons.Outlined.WifiTethering,
                    onClick = { onOpenRoute("hotspot") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HubActionRow(
                    title = "Data Plans & Quota Alerts",
                    subtitle = "Mobile ${FormatUtils.formatBytes(state.network.mobileBytes24h)} / ${state.dataPlanSettings.mobileQuotaMb} MB (Day ${state.dataPlanSettings.billingCycleStartDay})",
                    icon = Icons.Outlined.Speed,
                    onClick = { onOpenRoute("dataplan") }
                )
            }
        }
        item {
            GroupedSection(title = "Network Modules") {
                listOf(MonitorCategory.NETWORK_DATA, MonitorCategory.RADIO, MonitorCategory.FIREWALL).forEachIndexed { idx, category ->
                    if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    CompactCategoryRow(
                        category = category,
                        liveSummary = summaryFor(category, state),
                        onClick = { onSelectCategory(category) }
                    )
                }
            }
        }
    }
}

@Composable
fun DeviceTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit
) {
    val isTablet = LocalConfiguration.current.screenWidthDp >= 600
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = if (isTablet) 24.dp else 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            HeroMetricCard(
                title = "BATTERY & STORAGE",
                value = "${state.battery.levelPercent}% • ${state.battery.statusLabel}",
                subtitle = "${String.format(Locale.US, "%.2fW", state.battery.powerWatts)} • Storage ${FormatUtils.formatBytes(state.storage.usedBytes)} / ${FormatUtils.formatBytes(state.storage.totalBytes)}",
                pillText = state.batteryAnalytics.etaSummary,
                pillTone = if (state.battery.levelPercent <= 20) StatusTone.CRITICAL else StatusTone.GOOD,
                onClick = { onSelectCategory(MonitorCategory.BATTERY) }
            )
        }
        item {
            GroupedSection(title = "Hardware & Resources") {
                listOf(
                    MonitorCategory.BATTERY,
                    MonitorCategory.STORAGE,
                    MonitorCategory.CPU_RAM,
                    MonitorCategory.HARDWARE_INFO
                ).forEachIndexed { idx, category ->
                    if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    CompactCategoryRow(
                        category = category,
                        liveSummary = summaryFor(category, state),
                        onClick = { onSelectCategory(category) }
                    )
                }
            }
        }
    }
}

@Composable
fun ToolsTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit,
    onOpenRoute: (String) -> Unit
) {
    val availableCount = state.apiDiagnostics.count { it.state == CapabilityState.AVAILABLE }
    val totalCount = state.apiDiagnostics.size

    val isTablet = LocalConfiguration.current.screenWidthDp >= 600
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = if (isTablet) 24.dp else 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            GroupedSection(title = "Control & Safety") {
                HubActionRow(
                    title = "Game Lockout & Focus Guard",
                    subtitle = "Pooled budgets, TOTP unlock, Family sync & recovery",
                    icon = Icons.Outlined.Lock,
                    onClick = { onOpenRoute("lockout") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HubActionRow(
                    title = "Devices & Fleet",
                    subtitle = "Paired phones, remote budgets, Guest Visits & OTA",
                    icon = Icons.Outlined.PhoneAndroid,
                    onClick = { onOpenRoute("devices") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HubActionRow(
                    title = "Diagnostics & Active Tools Hub",
                    subtitle = "Hardware Self-Test, 1Hz HUD, Net C1, Snapshots, APK Export & Hygiene",
                    icon = Icons.Outlined.Speed,
                    onClick = { onOpenRoute("tools_hub") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HubActionRow(
                    title = "Privacy & Forensics Lab",
                    subtitle = "${state.cameraStatus} • ${state.micStatus}",
                    icon = Icons.Outlined.Policy,
                    onClick = { onOpenRoute("forensics") }
                )
            }
        }
        item {
            GroupedSection(title = "System & Setup") {
                HubActionRow(
                    title = "Setup Wizard",
                    subtitle = "Usage Access, Notification Listener & Shizuku",
                    icon = Icons.Outlined.Tune,
                    onClick = { onOpenRoute("setup") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HubActionRow(
                    title = "Settings & API Diagnostics",
                    subtitle = "$availableCount / $totalCount APIs available • Theme & Backup",
                    icon = Icons.Outlined.Settings,
                    onClick = { onOpenRoute("settings") }
                )
            }
        }
        item {
            GroupedSection(title = "Sensors, RF & Logs") {
                listOf(
                    MonitorCategory.SENSORS,
                    MonitorCategory.BLUETOOTH_RF,
                    MonitorCategory.GNSS_LOCATION,
                    MonitorCategory.PRIVACY,
                    MonitorCategory.SYSTEM_LOGS
                ).forEachIndexed { idx, category ->
                    if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    CompactCategoryRow(
                        category = category,
                        liveSummary = summaryFor(category, state),
                        onClick = { onSelectCategory(category) }
                    )
                }
            }
        }
    }
}

@Composable
private fun HubActionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactCategoryRow(
    category: MonitorCategory,
    liveSummary: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = category.icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = category.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = liveSummary,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun summaryFor(category: MonitorCategory, state: OmniUiState): String = when (category) {
    MonitorCategory.NETWORK_DATA ->
        "↓ ${FormatUtils.formatBytesPerSec(state.network.rxBytesPerSec)}  ↑ ${FormatUtils.formatBytesPerSec(state.network.txBytesPerSec)}"
    MonitorCategory.SCREEN_TIME ->
        if (state.screenTime.hasPermission) {
            "24h Screen Time: ${FormatUtils.formatDuration(state.screenTime.totalScreenTimeMs)}"
        } else {
            "Grant Usage Access to view screen time"
        }
    MonitorCategory.STORAGE ->
        "${FormatUtils.formatBytes(state.storage.usedBytes)} / ${FormatUtils.formatBytes(state.storage.totalBytes)} used"
    MonitorCategory.CPU_RAM -> {
        val cpuText = state.cpuRam.cpuUsagePercent?.let {
            String.format(Locale.US, "CPU %.1f%%", it)
        } ?: "App CPU ${FormatUtils.formatDuration(state.cpuRam.appCpuTimeMs)}"
        "$cpuText • RAM ${FormatUtils.formatBytes(state.cpuRam.usedRamBytes)} / ${FormatUtils.formatBytes(state.cpuRam.totalRamBytes)}"
    }
    MonitorCategory.BATTERY ->
        "${state.battery.levelPercent}% (${state.battery.statusLabel}) • ${String.format(Locale.US, "%.2fW", state.battery.powerWatts)} • ${state.batteryAnalytics.etaSummary}"
    MonitorCategory.PRIVACY ->
        "${state.privacyReports.size} installed apps audited"
    MonitorCategory.FIREWALL ->
        if (state.firewall.isActive) "Active • ${state.firewall.blockedPackages.size} blocked" else "Inactive • ${state.firewall.blockedPackages.size} rules"
    MonitorCategory.NOTIFICATIONS ->
        "${state.persistedNotifications.size} persisted notifications"
    MonitorCategory.RADIO -> {
        val wifiText = if (state.radio.wifiRssiDbm <= -120) "Wi-Fi Off" else "Wi-Fi ${state.radio.wifiRssiDbm} dBm"
        "${state.radio.activeTransport} • $wifiText"
    }
    MonitorCategory.SYSTEM_LOGS ->
        if (state.logs.isEmpty()) "Tap to load logs (on-demand)" else "${state.logs.size} log entries loaded"
    MonitorCategory.SENSORS ->
        "${state.sensorUtilities.totalDiscoveredSensors} sensors • Compass ${state.sensorUtilities.compassDegrees ?: "—"}°"
    MonitorCategory.HARDWARE_INFO ->
        "${state.hardware.displaySummary} • Thermal: ${state.hardware.thermalStatus}"
    MonitorCategory.BLUETOOTH_RF ->
        "BT: ${state.bluetoothRf.bluetoothState} • NFC: ${state.bluetoothRf.nfcState}"
    MonitorCategory.GNSS_LOCATION ->
        state.gnss.lastFixSummary
}
