package com.omnimonitor.app.ui.screens

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.asImageBitmap
import com.omnimonitor.app.ui.components.AppIconCache
import com.omnimonitor.app.ui.components.ChartPoint
import com.omnimonitor.app.ui.components.ScrubbableLineChart
import com.omnimonitor.app.ui.components.TapToZoomTreemap
import com.omnimonitor.app.ui.components.TreemapNode
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.export.TelemetryExporter
import com.omnimonitor.app.core.monitoring.LiveMonitorService
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import com.omnimonitor.app.ui.components.KeyValueRow
import com.omnimonitor.app.ui.components.MetricLineChart
import com.omnimonitor.app.ui.components.PermissionBanner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun NetworkDataScreen(state: OmniUiState) {
    val context = LocalContext.current
    val net = state.network
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!net.hasUsagePermission) {
            item {
                PermissionBanner(
                    title = "Usage Access Required",
                    description = "Grant Usage Access to inspect 24h Wi-Fi/Mobile totals and per-app data usage.",
                    buttonLabel = "Open Usage Access",
                    onAction = { PermissionChecker.openUsageAccessSettings(context) }
                )
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Live Download", FormatUtils.formatBytesPerSec(net.rxBytesPerSec))
                    KeyValueRow("Live Upload", FormatUtils.formatBytesPerSec(net.txBytesPerSec))
                    KeyValueRow("24h Wi-Fi", FormatUtils.formatBytes(net.wifiBytes24h))
                    KeyValueRow("24h Mobile", FormatUtils.formatBytes(net.mobileBytes24h))
                    KeyValueRow("24h Avg Rate", "${FormatUtils.formatBytes(net.rollingAvgBytesPerHour)}/hr")
                    Text(
                        text = "Note: Android NetworkStatsManager accounting may differ slightly from carrier billing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = {
                        val intent = Intent(context, LiveMonitorService::class.java).apply {
                            action = if (state.isLiveServiceRunning) LiveMonitorService.ACTION_STOP else LiveMonitorService.ACTION_START
                        }
                        if (state.isLiveServiceRunning) context.startService(intent) else context.startForegroundService(intent)
                    }) {
                        Text(if (state.isLiveServiceRunning) "Stop Background Live Monitor" else "Start Background Live Monitor")
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    val maxKb = (state.networkSpeedHistoryKb.maxOrNull() ?: 100f).coerceAtLeast(10f)
                    MetricLineChart(
                        title = "Live Throughput (KB/s)",
                        values = state.networkSpeedHistoryKb,
                        minY = 0f,
                        maxY = maxKb
                    )
                }
            }
        }
        items(net.topApps) { app ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(app.appName, fontWeight = FontWeight.SemiBold)
                    KeyValueRow(
                        "↓ ${FormatUtils.formatBytes(app.rxBytes)}  ↑ ${FormatUtils.formatBytes(app.txBytes)}",
                        FormatUtils.formatBytes(app.totalBytes)
                    )
                    Text(
                        text = "Foreground: ${FormatUtils.formatBytes(app.foregroundBytes)} • Background: ${FormatUtils.formatBytes(app.backgroundBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun ScreenTimeScreen(state: OmniUiState) {
    val context = LocalContext.current
    val st = state.screenTime
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!st.hasPermission) {
            item {
                PermissionBanner(
                    title = "Usage Access Required",
                    description = "Grant Usage Access to read app screen time and session history.",
                    buttonLabel = "Grant Usage Access",
                    onAction = { PermissionChecker.openUsageAccessSettings(context) }
                )
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Total Screen Time (24h)", FormatUtils.formatDuration(st.totalScreenTimeMs))
                    KeyValueRow("Active Apps", st.apps.size.toString())
                    KeyValueRow("Own Standby Bucket (T0)", st.ownStandbyBucket)
                    KeyValueRow("Unused Apps (30d+)", st.unusedApps30d.size.toString())
                }
            }
        }
        items(st.apps) { app ->
            val ratio = if (st.totalScreenTimeMs > 0) {
                (app.foregroundTimeMs.toFloat() / st.totalScreenTimeMs.toFloat()).coerceIn(0f, 1f)
            } else 0f
            var iconBmp by remember(app.packageName) { mutableStateOf<android.graphics.Bitmap?>(null) }
            androidx.compose.runtime.LaunchedEffect(app.packageName) {
                iconBmp = AppIconCache.loadIcon(context, app.packageName)
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (iconBmp != null) {
                        Image(
                            bitmap = iconBmp!!.asImageBitmap(),
                            contentDescription = app.appName,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        KeyValueRow(app.appName, FormatUtils.formatDuration(app.foregroundTimeMs))
                        LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
fun StorageScreen(
    state: OmniUiState,
    onScanCleaner: () -> Unit = {}
) {
    val context = LocalContext.current
    val storage = state.storage
    val usedRatio = if (storage.totalBytes > 0) {
        (storage.usedBytes.toFloat() / storage.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!state.capabilities.hasAllFilesAccess) {
            item {
                PermissionBanner(
                    title = "All Files Access Optional",
                    description = "Grant All Files Access for full DiskUsage-style directory breakdown.",
                    buttonLabel = "Manage Storage Access",
                    onAction = { PermissionChecker.openAllFilesSettings(context) }
                )
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Used", FormatUtils.formatBytes(storage.usedBytes))
                    KeyValueRow("Free", FormatUtils.formatBytes(storage.freeBytes))
                    KeyValueRow("Total", FormatUtils.formatBytes(storage.totalBytes))
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(progress = { usedRatio }, modifier = Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(10.dp))
                    Text("MediaStore Breakdown", fontWeight = FontWeight.SemiBold)
                    KeyValueRow("Images", FormatUtils.formatBytes(storage.mediaBreakdown.imagesBytes))
                    KeyValueRow("Videos", FormatUtils.formatBytes(storage.mediaBreakdown.videoBytes))
                    KeyValueRow("Audio", FormatUtils.formatBytes(storage.mediaBreakdown.audioBytes))
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onScanCleaner) {
                        Text("Scan Large & Duplicate Files")
                    }
                    if (state.storageCleaner.scannedFilesCount > 0) {
                        Spacer(modifier = Modifier.height(6.dp))
                        KeyValueRow("Scanned Files", state.storageCleaner.scannedFilesCount.toString())
                        KeyValueRow("Large Files (>25MB)", state.storageCleaner.largeFiles.size.toString())
                        KeyValueRow("Duplicate Groups", state.storageCleaner.duplicateGroups.size.toString())
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    val mediaChildren = listOf(
                        TreemapNode("img", "Images", storage.mediaBreakdown.imagesBytes),
                        TreemapNode("vid", "Videos", storage.mediaBreakdown.videoBytes),
                        TreemapNode("aud", "Audio", storage.mediaBreakdown.audioBytes)
                    )
                    val appChildren = storage.topApps.take(6).map {
                        TreemapNode(it.packageName, it.appName, it.totalBytes)
                    }
                    val rootNode = TreemapNode(
                        id = "root",
                        label = "Storage",
                        sizeBytes = storage.usedBytes,
                        children = listOf(
                            TreemapNode("media", "Media", mediaChildren.sumOf { it.sizeBytes }, mediaChildren),
                            TreemapNode("apps", "Top Apps", appChildren.sumOf { it.sizeBytes }, appChildren)
                        )
                    )
                    TapToZoomTreemap(root = rootNode)
                }
            }
        }
        if (storage.topDirectories.isNotEmpty()) {
            item {
                val topNodes = storage.topDirectories.take(6).filter { it.sizeBytes > 0L }
                val sumTop = topNodes.sumOf { it.sizeBytes }.coerceAtLeast(1L)
                val palette = listOf(
                    Color(0xFF1E88E5), Color(0xFF43A047), Color(0xFFFB8C00),
                    Color(0xFF8E24AA), Color(0xFFE53935), Color(0xFF00ACC1)
                )
                if (topNodes.isNotEmpty()) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text("Directory Treemap Strip", fontWeight = FontWeight.SemiBold)
                            Spacer(modifier = Modifier.height(8.dp))
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                            ) {
                                var xOffset = 0f
                                topNodes.forEachIndexed { idx, node ->
                                    val w = (node.sizeBytes.toFloat() / sumTop.toFloat()) * size.width
                                    drawRect(
                                        color = palette[idx % palette.size],
                                        topLeft = Offset(xOffset, 0f),
                                        size = Size(w, size.height)
                                    )
                                    xOffset += w
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            topNodes.forEach { node ->
                                KeyValueRow(node.name, FormatUtils.formatBytes(node.sizeBytes))
                            }
                        }
                    }
                }
            }
        }
        if (storage.topApps.isNotEmpty()) {
            item {
                Text("Top Apps by Storage", fontWeight = FontWeight.SemiBold)
            }
            items(storage.topApps) { app ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow(app.appName, FormatUtils.formatBytes(app.totalBytes))
                        Text(
                            text = "APK ${FormatUtils.formatBytes(app.appBytes)} • Data ${FormatUtils.formatBytes(app.dataBytes)} • Cache ${FormatUtils.formatBytes(app.cacheBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        items(storage.topDirectories) { node ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(node.name, FormatUtils.formatBytes(node.sizeBytes))
                    Text(
                        text = node.path,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun CpuRamScreen(state: OmniUiState) {
    val cr = state.cpuRam
    val ramRatio = if (cr.totalRamBytes > 0) {
        (cr.usedRamBytes.toFloat() / cr.totalRamBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow(
                        "System CPU",
                        cr.cpuUsagePercent?.let { String.format(Locale.US, "%.1f%%", it) }
                            ?: "Restricted (Android SELinux)"
                    )
                    cr.cpuUsagePercent?.let { pct ->
                        LinearProgressIndicator(
                            progress = { (pct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    KeyValueRow("App CPU Time", "${cr.appCpuTimeMs} ms")
                    KeyValueRow("CPU Cores", cr.cpuCores.toString())
                    KeyValueRow("Load Average", cr.loadAverage)
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("RAM Used", FormatUtils.formatBytes(cr.usedRamBytes))
                    KeyValueRow("RAM Available", FormatUtils.formatBytes(cr.availableRamBytes))
                    KeyValueRow("RAM Total", FormatUtils.formatBytes(cr.totalRamBytes))
                    KeyValueRow("Low Memory State", if (cr.isLowMemory) "Yes" else "No")
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { ramRatio }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    MetricLineChart(
                        title = "RAM Utilization History (%)",
                        values = state.ramUsageHistoryPercent,
                        minY = 0f,
                        maxY = 100f
                    )
                }
            }
        }
    }
}

@Composable
fun BatteryScreen(state: OmniUiState) {
    val b = state.battery
    val a = state.batteryAnalytics
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Level", "${b.levelPercent}%")
                    KeyValueRow("Status", b.statusLabel)
                    KeyValueRow("Estimated Time", a.etaSummary)
                    KeyValueRow(
                        "Rolling Rate",
                        a.ratePercentPerHour?.let { String.format(Locale.US, "%+.1f %%/hr (%d samples)", it, a.sampleCount) }
                            ?: "Collecting (${a.sampleCount} samples)"
                    )
                    KeyValueRow("Discharge Rate", a.dischargeWindowSummary)
                    KeyValueRow("Charger Quality", b.chargerQuality)
                    KeyValueRow("Power", String.format(Locale.US, "%.2f W", b.powerWatts))
                    KeyValueRow("Thermal Status", b.thermalStatus)
                    KeyValueRow("Health", b.healthLabel)
                    KeyValueRow("Temperature", "${b.temperatureCelsius} °C")
                    KeyValueRow("Voltage", "${b.voltageMv} mV")
                    KeyValueRow("Current", "${b.currentMicroAmps} µA")
                    KeyValueRow("Technology", b.technology)
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    MetricLineChart(
                        title = "Battery Level History (${state.batteryHistoryLevels.size} samples)",
                        values = state.batteryHistoryLevels,
                        minY = 0f,
                        maxY = 100f
                    )
                    if (state.batteryHistoryLevels.size >= 2) {
                        Spacer(modifier = Modifier.height(12.dp))
                        ScrubbableLineChart(
                            title = "Scrub Battery Samples",
                            points = state.batteryHistoryLevels.mapIndexed { idx, v ->
                                ChartPoint("#${idx + 1}", v)
                            },
                            unit = "%"
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PrivacyScreen(
    state: OmniUiState,
    onOpenDossier: (String) -> Unit = {}
) {
    var query by remember { mutableStateOf("") }
    var filterMode by remember { mutableStateOf("USER") }

    val filtered = remember(state.privacyReports, query, filterMode) {
        state.privacyReports.filter { report ->
            val matchesFilter = when (filterMode) {
                "USER" -> !report.isSystemApp
                "HIGH_RISK" -> report.dangerousPermissions.size >= 3
                "SIDELOAD" -> report.installerSource == "Sideloaded" || report.installerSource == "Unknown / ADB"
                else -> true
            }
            val matchesQuery = query.isBlank() ||
                report.appName.contains(query, ignoreCase = true) ||
                report.packageName.contains(query, ignoreCase = true)
            matchesFilter && matchesQuery
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search apps (${filtered.size})") },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = filterMode == "USER", onClick = { filterMode = "USER" }, label = { Text("User Apps") })
                FilterChip(selected = filterMode == "HIGH_RISK", onClick = { filterMode = "HIGH_RISK" }, label = { Text("3+ Dangerous") })
                FilterChip(selected = filterMode == "SIDELOAD", onClick = { filterMode = "SIDELOAD" }, label = { Text("Sideloaded") })
                FilterChip(selected = filterMode == "ALL", onClick = { filterMode = "ALL" }, label = { Text("All (${state.privacyReports.size})") })
            }
        }
        items(filtered) { report ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenDossier(report.packageName) }
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(
                        report.appName,
                        "${report.dangerousPermissions.size} dangerous"
                    )
                    Text(
                        text = "${report.installerSource} • SDK ${report.targetSdk} • Exported A:${report.exportedActivities} S:${report.exportedServices} R:${report.exportedReceivers} P:${report.exportedProviders}" +
                            (if (report.isDebuggable) " • DEBUGGABLE" else "") +
                            (if (report.detectedSdkHints.isNotEmpty()) " • SDKs: ${report.detectedSdkHints.joinToString()}" else ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = report.dangerousPermissions.ifEmpty { listOf("No dangerous permissions") }
                            .joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun FirewallScreen(
    state: OmniUiState,
    onTogglePackage: (String) -> Unit
) {
    val context = LocalContext.current
    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            context.startService(
                Intent(context, LocalFirewallVpnService::class.java).apply {
                    action = LocalFirewallVpnService.ACTION_START
                }
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow(
                        "Local VPN Firewall",
                        if (state.firewall.isActive) "Active" else "Stopped"
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = {
                        if (state.firewall.isActive) {
                            context.startService(
                                Intent(context, LocalFirewallVpnService::class.java).apply {
                                    action = LocalFirewallVpnService.ACTION_STOP
                                }
                            )
                        } else {
                            val prep = VpnService.prepare(context)
                            if (prep != null) {
                                vpnLauncher.launch(prep)
                            } else {
                                context.startService(
                                    Intent(context, LocalFirewallVpnService::class.java).apply {
                                        action = LocalFirewallVpnService.ACTION_START
                                    }
                                )
                            }
                        }
                    }) {
                        Text(if (state.firewall.isActive) "Stop Firewall" else "Start Firewall")
                    }
                }
            }
        }

        if (state.firewall.recentLogs.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("Blocked Packet / DNS Log (${state.firewall.recentLogs.size})", fontWeight = FontWeight.SemiBold)
                        state.firewall.recentLogs.take(10).forEach { log ->
                            val target = log.dnsQuery ?: "${log.destIp}:${log.destPort}"
                            KeyValueRow(log.protocol, target)
                        }
                    }
                }
            }
        }

        items(state.privacyReports.filter { !it.isSystemApp }) { app ->
            val isBlocked = app.packageName in state.firewall.blockedPackages
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(app.appName, fontWeight = FontWeight.Medium)
                        Text(
                            app.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isBlocked,
                        onCheckedChange = { onTogglePackage(app.packageName) }
                    )
                }
            }
        }
    }
}

@Composable
fun NotificationsScreen(state: OmniUiState) {
    val context = LocalContext.current
    val fmt = SimpleDateFormat("MMM dd HH:mm:ss", Locale.US)
    val topSenders = remember(state.persistedNotifications) {
        state.persistedNotifications.groupingBy { it.packageName }.eachCount()
            .entries.sortedByDescending { it.value }.take(5)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!state.capabilities.hasNotificationListener) {
            item {
                PermissionBanner(
                    title = "Notification Access Required",
                    description = "Enable Notification Access to log incoming notifications and interruption frequency.",
                    buttonLabel = "Enable Notification Access",
                    onAction = { PermissionChecker.openNotificationListenerSettings(context) }
                )
            }
        }
        if (topSenders.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("Top Interrupting Apps (Room)", fontWeight = FontWeight.SemiBold)
                        topSenders.forEach { (pkg, count) ->
                            KeyValueRow(pkg, "$count notifications")
                        }
                    }
                }
            }
        }
        items(state.persistedNotifications) { rec ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(rec.packageName, fmt.format(Date(rec.timestampUtc)))
                    Text(
                        text = rec.titleOptIn ?: "Category: ${rec.category ?: "default"} (title opt-in off)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun RadioScreen(
    state: OmniUiState,
    onRunHealthCheck: () -> Unit = {},
    onRunRawDns: (String) -> Unit = {},
    onInspectTls: (String) -> Unit = {}
) {
    val r = state.radio
    val h = r.internetHealth
    val link = state.linkAndInterfaces
    var hostInput by remember { mutableStateOf("example.com") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Active Transport", r.activeTransport)
                    KeyValueRow("Interface", link.interfaceName)
                    KeyValueRow("Private DNS", link.privateDnsServer)
                    KeyValueRow("DNS Servers", link.dnsServers.joinToString(", ").ifBlank { "None" })
                    KeyValueRow("Wi-Fi Signal (RSSI)", if (r.wifiRssiDbm <= -120) "Disconnected" else "${r.wifiRssiDbm} dBm")
                    KeyValueRow("Wi-Fi Link Speed", if (r.wifiLinkSpeedMbps <= 0) "—" else "${r.wifiLinkSpeedMbps} Mbps")
                    KeyValueRow("Wi-Fi Frequency", if (r.wifiFrequencyMhz <= 0) "—" else "${r.wifiFrequencyMhz} MHz")
                    KeyValueRow("Cellular Operator", r.cellularOperator)
                    KeyValueRow("Cellular Network", r.cellularNetworkType)
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Internet Health (DNS / TCP / HTTPS)", fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow("Status", h.summary)
                    KeyValueRow("DNS Latency", h.dnsLatencyMs?.let { "$it ms" } ?: "—")
                    KeyValueRow("TCP 443 Latency", h.tcpLatencyMs?.let { "$it ms" } ?: "—")
                    KeyValueRow("HTTPS Latency", h.httpsLatencyMs?.let { "$it ms" } ?: "—")
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onRunHealthCheck) {
                        Text("Run Internet Health Check")
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Deep DNS & TLS Certificate Inspector", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = hostInput,
                        onValueChange = { hostInput = it },
                        label = { Text("Domain / Host") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onRunRawDns(hostInput) }) { Text("Raw DNS Query") }
                        Button(onClick = { onInspectTls(hostInput) }) { Text("Inspect TLS Cert") }
                    }
                    state.rawDnsResult?.let { dns ->
                        KeyValueRow("Raw DNS (${dns.domain})", "${dns.latencyMs} ms")
                        Text(dns.answerSummary, style = MaterialTheme.typography.bodySmall)
                    }
                    state.tlsCertReport?.let { cert ->
                        KeyValueRow("TLS", "${cert.protocol} • ${cert.cipherSuite}")
                        Text("Subject: ${cert.subject}", style = MaterialTheme.typography.bodySmall)
                        Text("Issuer: ${cert.issuer}", style = MaterialTheme.typography.bodySmall)
                        Text("Expires: ${cert.validUntil}", style = MaterialTheme.typography.bodySmall)
                        Text("SHA-256: ${cert.sha256Fingerprint.take(47)}...", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
        if (link.localInterfaces.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Active Network Interfaces", fontWeight = FontWeight.SemiBold)
                        link.localInterfaces.forEach { line ->
                            Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SystemLogsScreen(
    state: OmniUiState,
    onLoadLogs: () -> Unit = {}
) {
    val context = LocalContext.current
    var levelFilter by remember { mutableStateOf("ALL") }
    var search by remember { mutableStateOf("") }
    var exportNote by remember { mutableStateOf<String?>(null) }

    val filtered = remember(state.logs, levelFilter, search) {
        state.logs.filter { entry ->
            (levelFilter == "ALL" || entry.level == levelFilter) &&
                (search.isBlank() || entry.rawLine.contains(search, ignoreCase = true))
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Log Source: ${if (state.capabilities.hasReadLogs) "Authorized System Logcat" else "App-Owned Logs (Standard)"}", fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onLoadLogs) { Text("Load Logs") }
                        if (filtered.isNotEmpty()) {
                            Button(onClick = {
                                val f = TelemetryExporter.exportLogsTxt(context, filtered.map { it.rawLine })
                                exportNote = "Saved: ${f.name}"
                            }) { Text("Export .txt") }
                        }
                    }
                    exportNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        label = { Text("Filter logs (${filtered.size})") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("ALL", "E", "W", "I", "D").forEach { lvl ->
                            FilterChip(selected = levelFilter == lvl, onClick = { levelFilter = lvl }, label = { Text(lvl) })
                        }
                    }
                }
            }
        }
        items(filtered) { entry ->
            Text(
                text = entry.rawLine,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
fun SensorsScreen(state: OmniUiState) {
    val context = LocalContext.current
    val u = state.sensorUtilities
    var isRecording by remember { mutableStateOf(false) }
    val recordedRows = remember { mutableListOf<Triple<Long, String, String>>() }
    var exportNote by remember { mutableStateOf<String?>(null) }

    if (isRecording) {
        val ts = System.currentTimeMillis()
        state.sensors.forEach { s ->
            recordedRows += Triple(ts, s.name, s.formattedValues)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Everyday Sensor Utilities", fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow(
                        "Compass",
                        u.compassDegrees?.let { "$it° (${u.compassCardinal})" } ?: "Waiting for mag/accel"
                    )
                    KeyValueRow(
                        "Bubble Level (Pitch / Roll)",
                        if (u.levelPitchDeg != null && u.levelRollDeg != null) "${u.levelPitchDeg}° / ${u.levelRollDeg}°" else "Waiting..."
                    )
                    KeyValueRow(
                        "Ambient Light",
                        u.ambientLux?.let { String.format(Locale.US, "%.1f lx", it) } ?: "Unavailable"
                    )
                    KeyValueRow(
                        "Barometer / Est. Altitude",
                        if (u.pressureHpa != null && u.estimatedAltitudeMeters != null) {
                            String.format(Locale.US, "%.1f hPa (~%.0f m)", u.pressureHpa, u.estimatedAltitudeMeters)
                        } else "Unavailable"
                    )
                    KeyValueRow("Total Discovered Sensors", u.totalDiscoveredSensors.toString())
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (!isRecording) {
                                recordedRows.clear()
                                exportNote = null
                            }
                            isRecording = !isRecording
                        }) {
                            Text(if (isRecording) "Stop Recording (${recordedRows.size})" else "Record CSV")
                        }
                        if (!isRecording && recordedRows.isNotEmpty()) {
                            Button(onClick = {
                                val f = TelemetryExporter.exportSensorCsv(context, recordedRows.toList())
                                exportNote = "Saved: ${f.name}"
                            }) { Text("Export CSV") }
                        }
                    }
                    exportNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                }
            }
        }
        items(state.sensors) { sensor ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(sensor.name, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "${sensor.vendor} • ${sensor.powerMa} mA",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = sensor.formattedValues,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

@Composable
fun HardwareInfoScreen(state: OmniUiState) {
    val hw = state.hardware
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Model", hw.model)
                    KeyValueRow("SoC / Hardware", hw.socInfo)
                    KeyValueRow("OS", hw.androidVersion)
                    KeyValueRow("Security Patch", hw.securityPatch)
                    KeyValueRow("Kernel", hw.kernelVersion)
                    KeyValueRow("ABIs", hw.abis)
                    KeyValueRow("Display", hw.displaySummary)
                    KeyValueRow("Thermal Status", hw.thermalStatus)
                    KeyValueRow("BLE / NFC / UWB", "${hw.hasBle} / ${hw.hasNfc} / ${hw.hasUwb}")
                }
            }
        }
    }
}

@Composable
fun BluetoothRfScreen(
    state: OmniUiState,
    onToggleBleScan: () -> Unit = {}
) {
    val bt = state.bluetoothRf
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Bluetooth", bt.bluetoothState)
                    KeyValueRow("BLE Supported", if (bt.bleSupported) "Yes" else "No")
                    KeyValueRow("LE Audio", bt.leAudioSupported)
                    KeyValueRow("NFC", bt.nfcState)
                    KeyValueRow("Bonded Devices", if (bt.needsBluetoothPermission) "Permission required" else bt.bondedDevices.size.toString())
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onToggleBleScan) {
                        Text(if (bt.isScanningBle) "Stop BLE Scan (${bt.bleBeacons.size})" else "Scan BLE Beacons")
                    }
                }
            }
        }
        items(bt.bleBeacons) { beacon ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(beacon.name, "${beacon.rssiDbm} dBm")
                    Text(beacon.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
        items(bt.bondedDevices) { dev ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(dev, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
fun GnssScreen(state: OmniUiState) {
    val g = state.gnss
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Location Permission", if (g.hasLocationPermission) "Granted" else "Needs Access")
                    KeyValueRow("Enabled Providers", g.enabledProviders.joinToString(", ").ifBlank { "None" })
                    KeyValueRow("Last Fix", g.lastFixSummary)
                    KeyValueRow("Accuracy", g.accuracyMeters?.let { String.format(Locale.US, "%.1f m", it) } ?: "—")
                    KeyValueRow("Altitude", g.altitudeMeters?.let { String.format(Locale.US, "%.1f m", it) } ?: "—")
                    KeyValueRow("Speed", g.speedMps?.let { String.format(Locale.US, "%.1f m/s", it) } ?: "—")
                    KeyValueRow("Satellites Visible", "${g.satellites.size} (${g.satellites.count { it.usedInFix }} in fix)")
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("GNSS Satellite Skyplot", fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(8.dp))
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                    ) {
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val radius = (minOf(size.width, size.height) / 2f) - 10f
                        listOf(1f, 0.66f, 0.33f).forEach { scale ->
                            drawCircle(
                                color = Color.Gray.copy(alpha = 0.4f),
                                radius = radius * scale,
                                center = center,
                                style = Stroke(width = 2f)
                            )
                        }
                        g.satellites.forEach { sat ->
                            val r = radius * ((90f - sat.elevationDeg.coerceIn(0f, 90f)) / 90f)
                            val rad = Math.toRadians((sat.azimuthDeg - 90f).toDouble())
                            val x = center.x + (r * cos(rad)).toFloat()
                            val y = center.y + (r * sin(rad)).toFloat()
                            drawCircle(
                                color = if (sat.usedInFix) Color(0xFF43A047) else Color(0xFF1E88E5),
                                radius = 7f,
                                center = Offset(x, y)
                            )
                        }
                    }
                }
            }
        }
        items(g.satellites.take(20)) { sat ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    KeyValueRow("${sat.constellation} #${sat.svid}", if (sat.usedInFix) "IN FIX" else "Visible")
                    Text(
                        text = "C/N0 ${sat.cn0DbHz} dB-Hz • El ${sat.elevationDeg.toInt()}° • Az ${sat.azimuthDeg.toInt()}°",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}
