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
                    var showAllPerms by remember(report.packageName) { mutableStateOf(false) }
                    val perms = report.dangerousPermissions
                    val shownPerms = if (showAllPerms || perms.size <= 5) perms else perms.take(5)
                    Text(
                        text = shownPerms.ifEmpty { listOf("No dangerous permissions") }.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (perms.size > 5) {
                        androidx.compose.material3.TextButton(
                            onClick = { showAllPerms = !showAllPerms },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text(if (showAllPerms) "Show fewer" else "Show all ${perms.size}")
                        }
                    }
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

