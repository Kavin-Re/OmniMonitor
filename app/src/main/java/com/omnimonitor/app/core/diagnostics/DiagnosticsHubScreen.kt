package com.omnimonitor.app.core.diagnostics

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.ui.components.rememberDocumentSaver
import com.omnimonitor.app.core.monitoring.FloatingHudService
import com.omnimonitor.app.core.monitoring.LiveMonitorControl
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omnimonitor.app.core.qr.QrCodeCard
import com.omnimonitor.app.core.security.AppLockGuard
import com.omnimonitor.app.telemetry.network.NetworkDeepToolsC1
import com.omnimonitor.app.ui.components.SegmentedPillTabs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DiagnosticsHubScreen(
    batteryPercent: Int,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Hardware", "Network Probes", "Snapshots", "Hygiene")

    var hwResults by remember { mutableStateOf(HardwareSelfTestSuite.runProbe(context)) }
    var httpUrl by remember { mutableStateOf("https://example.com") }
    var netOutput by remember { mutableStateOf<String?>(null) }
    var wifiSsid by remember { mutableStateOf("MyWiFi") }
    var wifiPass by remember { mutableStateOf("") }
    var snapshots by remember { mutableStateOf<List<DeviceSnapshot>>(emptyList()) }
    var snapDiffText by remember { mutableStateOf<String?>(null) }
    var apkExportPkg by remember { mutableStateOf(context.packageName) }
    var apkExportStatus by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Diagnostics & Active Tools Hub", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            SegmentedPillTabs(
                tabs = tabs,
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it }
            )
        }

        when (selectedTab) {
            0 -> {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val passRate = HardwareSelfTestSuite.summarizePassRate(hwResults)
                            Text("Hardware Self-Test ($passRate% sensors/hw ready)", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { hwResults = HardwareSelfTestSuite.runProbe(context) }) {
                                    Text("Re-run Probe")
                                }
                                val hudRuns by FloatingHudService.isRunning.collectAsStateWithLifecycle()
                                Button(onClick = {
                                    when {
                                        hudRuns -> LiveMonitorControl.stopHud(context)
                                        !Settings.canDrawOverlays(context) ->
                                            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                        else -> LiveMonitorControl.startHud(context)
                                    }
                                }) { Text(if (hudRuns) "Stop HUD" else "Start 1Hz HUD") }
                            }
                        }
                    }
                }
                items(hwResults, key = { it.id }) { res ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("${res.name}: ${res.status.name}", fontWeight = FontWeight.Medium)
                            Text(res.detail, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            1 -> {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("SSRF-Safe HTTP, RDAP & Wi-Fi-Bound Probe", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(
                                value = httpUrl,
                                onValueChange = { httpUrl = it },
                                label = { Text("URL or Domain/IP") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        val r = NetworkDeepToolsC1.inspectHttpSsrfSafe(httpUrl)
                                        netOutput = if (r.allowed) "HTTP ${r.statusCode} (${r.elapsedMs}ms) ${r.contentType ?: r.error.orEmpty()}" else "Blocked: ${r.error}"
                                    }
                                }) { Text("HTTP Check") }
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        val host = httpUrl.removePrefix("https://").removePrefix("http://").substringBefore("/")
                                        netOutput = NetworkDeepToolsC1.queryRdap(host).take(300)
                                    }
                                }) { Text("RDAP") }
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        val ok = NetworkDeepToolsC1.checkWifiBoundConnectivity(context)
                                        netOutput = "3s Wi-Fi-Bound Check: ${if (ok) "REACHABLE" else "UNREACHABLE"}"
                                    }
                                }) { Text("Wi-Fi 3s") }
                            }
                            netOutput?.let { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Wi-Fi QR & IP-Only /24 LAN Enum", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(value = wifiSsid, onValueChange = { wifiSsid = it }, label = { Text("SSID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(value = wifiPass, onValueChange = { wifiPass = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            val wifiPayload = NetworkDeepToolsC1.buildWifiQrPayload(wifiSsid, wifiPass)
                            Text(wifiPayload, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            QrCodeCard(payload = wifiPayload, label = "Scan to join $wifiSsid", sizeDp = 160.dp)
                            Text("Sample /24 Hosts: ${NetworkDeepToolsC1.enumerateSubnetHostsIpOnly("192.168.1.0/24", 5).joinToString()}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            2 -> {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Device Snapshots & Diff (${snapshots.size} saved)", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        val snap = withContext(Dispatchers.IO) {
                                            val pm = context.packageManager
                                            val pkgs = pm.getInstalledPackages(PackageManager.GET_META_DATA).map { p ->
                                                val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
                                                PackageSnapshotEntry(
                                                    p.packageName,
                                                    vCode,
                                                    p.versionName.orEmpty(),
                                                    (p.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
                                                )
                                            }
                                            val stat = StatFs(Environment.getDataDirectory().path)
                                            val freeMb = stat.availableBytes / (1024L * 1024L)
                                            DeviceSnapshot("Snap #${snapshots.size + 1}", System.currentTimeMillis(), batteryPercent, freeMb, pkgs)
                                        }
                                        snapshots = snapshots + snap
                                    }
                                }) { Text("Capture Snapshot") }
                                if (snapshots.size >= 2) {
                                    OutlinedButton(onClick = {
                                        val d = DeviceSnapshotEngine.diff(snapshots[snapshots.size - 2], snapshots.last())
                                        snapDiffText = "Added: ${d.addedPackages.size}, Removed: ${d.removedPackages.size}, Upgraded: ${d.upgradedPackages.size}, Batt Δ: ${d.batteryDelta}%, Storage Δ: ${d.freeStorageDeltaMb}MB"
                                    }) { Text("Diff Last 2") }
                                }
                            }
                            snapDiffText?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Split-Aware APK Export", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(value = apkExportPkg, onValueChange = { apkExportPkg = it }, label = { Text("Package Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            val apkSaver = rememberDocumentSaver { apkExportStatus = it }
                            Button(onClick = {
                                val pkg = apkExportPkg.trim()
                                if (ApkExportAndFreeze.collectApkPaths(context, pkg).isEmpty()) {
                                    apkExportStatus = "No installed app with that package name."
                                } else {
                                    apkSaver.save("$pkg.zip", "application/zip") { ApkExportAndFreeze.writeSplitApks(context, pkg, it) }
                                }
                            }) { Text("Export Split APKs (.zip)") }
                            apkExportStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }

            else -> {
                item {
                    val adbOn = Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
                    val privateDnsMode = runCatching {
                        Settings.Global.getString(context.contentResolver, "private_dns_mode")
                    }.getOrNull()
                    val privateDnsEnabled = !privateDnsMode.equals("off", ignoreCase = true)
                    val wifiScanAlways = runCatching {
                        Settings.Global.getInt(context.contentResolver, "wifi_scan_always_enabled", 0) == 1
                    }.getOrDefault(false)
                    val report = PrivacyHygieneChecklist.evaluate(
                        privateDnsEnabled = privateDnsEnabled,
                        usbDebuggingEnabled = adbOn,
                        appLockEnabled = AppLockGuard.appLockEnabled,
                        flagSecureEnabled = AppLockGuard.flagSecureEnabled,
                        wifiScanningAlwaysAvailable = wifiScanAlways
                    )
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Privacy Hygiene Score: ${report.scorePercent}%", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            report.items.forEach { item ->
                                Text(
                                    text = "${if (item.passed) "PASS" else "WARN"} • ${item.title}: ${if (item.passed) "OK" else item.recommendation}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
