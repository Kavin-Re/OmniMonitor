package com.omnimonitor.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.MonitorCategory
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.ui.components.KeyValueRow
import java.util.Locale

@Composable
fun TodayTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit,
    onOpenRoute: (String) -> Unit
) {
    val hotspotText = if (state.hotspot.tetheringAvailable && state.hotspot.tetheringBytes24h != null) {
        FormatUtils.formatBytes(state.hotspot.tetheringBytes24h)
    } else {
        "N/A"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Daily Insights • Health ${state.healthScore}/100",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow(
                        "Screen Time (24h)",
                        if (state.screenTime.hasPermission) FormatUtils.formatDuration(state.screenTime.totalScreenTimeMs)
                        else "Needs Usage Access"
                    )
                    KeyValueRow(
                        "Battery & ETA",
                        "${state.battery.levelPercent}% • ${state.batteryAnalytics.etaSummary}"
                    )
                    KeyValueRow(
                        "Mobile / Hotspot (24h)",
                        "${FormatUtils.formatBytes(state.network.mobileBytes24h)} / $hotspotText"
                    )
                    KeyValueRow(
                        "Unlocks / Notifications",
                        "${state.timelineSummary.screenUnlockCount} / ${state.persistedNotifications.size}"
                    )
                }
            }
        }

        item {
            HubActionCard(
                title = "Between X & Y Inspector",
                subtitle = "Unified phone replay (${state.timelineSummary.events.size} events in window)",
                summary = "${state.timelineSummary.distinctAppsOpened.size} apps • ${state.timelineSummary.screenUnlockCount} unlocks • ${state.timelineSummary.hotspotEventsCount} hotspot events",
                icon = Icons.Outlined.History,
                onClick = { onOpenRoute("timeline") }
            )
        }

        val pinnedCategories = MonitorCategory.entries.filter { it.route in state.dataPlanSettings.pinnedRoutes }
        if (pinnedCategories.isNotEmpty()) {
            item {
                Text(
                    text = "Pinned to Today",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(pinnedCategories) { category ->
                CategorySummaryCard(
                    category = category,
                    liveSummary = summaryFor(category, state),
                    onClick = { onSelectCategory(category) }
                )
            }
        }

        items(listOf(MonitorCategory.SCREEN_TIME, MonitorCategory.NOTIFICATIONS)) { category ->
            CategorySummaryCard(
                category = category,
                liveSummary = summaryFor(category, state),
                onClick = { onSelectCategory(category) }
            )
        }

        if (state.intelligenceInsights.isNotEmpty()) {
            item {
                Text(
                    text = "Intelligence Signals (#101–#113)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(state.intelligenceInsights) { insight ->
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow("${insight.ruleId} ${insight.title}", insight.severity)
                        Text(
                            text = insight.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun NetworkTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit,
    onOpenRoute: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            HubActionCard(
                title = "Hotspot & Tethering",
                subtitle = "AP State observation vs. UID_TETHERING accounting",
                summary = when (state.hotspot.isApEnabled) {
                    true -> "AP Active • 24h Tethering: ${state.hotspot.tetheringBytes24h?.let { FormatUtils.formatBytes(it) } ?: "Unavailable"}"
                    false -> "AP Off • ${state.hotspotSessions.size} recorded sessions"
                    null -> "AP State OEM Restricted"
                },
                icon = Icons.Outlined.WifiTethering,
                onClick = { onOpenRoute("hotspot") }
            )
        }
        item {
            HubActionCard(
                title = "Data Plans & Quota Alerts",
                subtitle = "Billing cycle day ${state.dataPlanSettings.billingCycleStartDay} • 80% / 100% warnings",
                summary = "Mobile ${FormatUtils.formatBytes(state.network.mobileBytes24h)} / ${state.dataPlanSettings.mobileQuotaMb} MB",
                icon = Icons.Outlined.Speed,
                onClick = { onOpenRoute("dataplan") }
            )
        }
        items(
            listOf(
                MonitorCategory.NETWORK_DATA,
                MonitorCategory.RADIO,
                MonitorCategory.FIREWALL
            )
        ) { category ->
            CategorySummaryCard(
                category = category,
                liveSummary = summaryFor(category, state),
                onClick = { onSelectCategory(category) }
            )
        }
    }
}

@Composable
fun DeviceTabScreen(
    state: OmniUiState,
    onSelectCategory: (MonitorCategory) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(
            listOf(
                MonitorCategory.BATTERY,
                MonitorCategory.STORAGE,
                MonitorCategory.CPU_RAM,
                MonitorCategory.HARDWARE_INFO
            )
        ) { category ->
            CategorySummaryCard(
                category = category,
                liveSummary = summaryFor(category, state),
                onClick = { onSelectCategory(category) }
            )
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

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            HubActionCard(
                title = "Game Lockout & Focus Guard",
                subtitle = "Pooled game budgets, TOTP unlock, T2 suspend & recovery",
                summary = "Restrict games & web-games with cross-device TOTP",
                icon = Icons.Outlined.Lock,
                onClick = { onOpenRoute("lockout") }
            )
        }
        item {
            HubActionCard(
                title = "Diagnostics & Active Tools Hub",
                subtitle = "Hardware Self-Test, 1Hz HUD, Net C1, Snapshots, APK Export & Hygiene",
                summary = "All active utilities & hardware probes",
                icon = Icons.Outlined.Speed,
                onClick = { onOpenRoute("tools_hub") }
            )
        }
        item {
            HubActionCard(
                title = "Setup Wizard",
                subtitle = "Guided permissions: Usage Access, Notifications, Shizuku",
                summary = "Configure device capabilities",
                icon = Icons.Outlined.Tune,
                onClick = { onOpenRoute("setup") }
            )
        }
        item {
            HubActionCard(
                title = "Settings & API Diagnostics",
                subtitle = "Live capability matrix & notification privacy tiers",
                summary = "$availableCount / $totalCount APIs available on this device",
                icon = Icons.Outlined.Settings,
                onClick = { onOpenRoute("settings") }
            )
        }
        item {
            HubActionCard(
                title = "Privacy & Forensics Lab",
                subtitle = "Cam/Mic observers, Deep Sleep, ExitInfo, EXIF/URL & 16KB ELF",
                summary = "${state.cameraStatus} • ${state.micStatus}",
                icon = Icons.Outlined.Policy,
                onClick = { onOpenRoute("forensics") }
            )
        }
        items(
            listOf(
                MonitorCategory.SENSORS,
                MonitorCategory.BLUETOOTH_RF,
                MonitorCategory.GNSS_LOCATION,
                MonitorCategory.PRIVACY,
                MonitorCategory.SYSTEM_LOGS
            )
        ) { category ->
            CategorySummaryCard(
                category = category,
                liveSummary = summaryFor(category, state),
                onClick = { onSelectCategory(category) }
            )
        }
    }
}

@Composable
private fun HubActionCard(
    title: String,
    subtitle: String,
    summary: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(30.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = summary,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun CategorySummaryCard(
    category: MonitorCategory,
    liveSummary: String,
    onClick: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = category.icon,
                contentDescription = category.title,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = category.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = category.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = liveSummary,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary
                )
            }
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
        } ?: "App CPU ${state.cpuRam.appCpuTimeMs}ms"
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
