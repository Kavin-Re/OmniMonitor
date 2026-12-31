package com.omnimonitor.app.ui.screens

import com.omnimonitor.app.ui.components.AlertsOffNotice
import com.omnimonitor.app.ui.components.rememberAlertsAccess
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
import com.omnimonitor.app.ui.components.VpnSlotDialog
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
    val alerts = rememberAlertsAccess()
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
                        if (state.isLiveServiceRunning) {
                            context.startService(intent)
                        } else {
                            alerts.askIfNeeded()
                            context.startForegroundService(intent)
                        }
                    }) {
                        Text(if (state.isLiveServiceRunning) "Stop Background Live Monitor" else "Start Background Live Monitor")
                    }
                    if (state.isLiveServiceRunning) AlertsOffNotice(alerts)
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

    var askForVpnSlot by remember { mutableStateOf(false) }
    if (askForVpnSlot) {
        VpnSlotDialog(
            filterName = "the local firewall",
            onConfirm = { VpnService.prepare(context)?.let(vpnLauncher::launch) },
            onDismiss = { askForVpnSlot = false }
        )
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
                                askForVpnSlot = true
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
