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
                    KeyValueRow("App CPU Time", com.omnimonitor.app.core.FormatUtils.formatDuration(cr.appCpuTimeMs))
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

/** The five apps that were on screen the longest, or null when nothing was measured. */
internal fun screenTimeShares(state: OmniUiState): List<Pair<String, Long>>? {
    val total = state.screenTime.totalScreenTimeMs
    if (total <= 0L) return null
    return state.screenTime.apps.sortedByDescending { it.foregroundTimeMs }.take(5).map { it.appName to it.foregroundTimeMs * 100 / total }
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
                        "Rate Since Plugging or Unplugging",
                        a.ratePercentPerHour?.let { String.format(Locale.US, "%+.1f %%/hr (%d samples)", it, a.sampleCount) }
                            ?: "${a.etaSummary} (${a.sampleCount} samples)"
                    )
                    KeyValueRow("Last Discharge", a.dischargeWindowSummary)
                    KeyValueRow("Charger Quality", b.chargerQuality)
                    KeyValueRow("Power", String.format(Locale.US, "%.2f W", b.powerWatts))
                    KeyValueRow("Thermal Status", b.thermalStatus)
                    b.thermalHeadroom?.let { hr ->
                        KeyValueRow("Thermal Headroom (30s)", String.format(Locale.US, "%.2f", hr))
                    }
                    KeyValueRow("Health", b.healthLabel)
                    b.cycleCount?.let { cycles ->
                        KeyValueRow("Charge Cycles", "$cycles cycles")
                    }
                    KeyValueRow("Temperature", "${b.temperatureCelsius} °C")
                    KeyValueRow("Voltage", "${b.voltageMv} mV")
                    KeyValueRow("Current", b.currentMicroAmps?.let { "$it µA" } ?: "Unsupported")
                    KeyValueRow("Technology", b.technology)
                }
            }
        }
        screenTimeShares(state)?.let { shares ->
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Share of screen time (24h)", fontWeight = FontWeight.SemiBold)
                        shares.forEach { (app, percent) -> KeyValueRow(app, "$percent%") }
                        Text(
                            "Android does not tell apps how much battery each app used.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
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

