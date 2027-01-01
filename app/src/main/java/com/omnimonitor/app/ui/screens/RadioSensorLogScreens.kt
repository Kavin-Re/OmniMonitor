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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import com.omnimonitor.app.ui.components.rememberDocumentSaver
import com.omnimonitor.app.telemetry.sensors.SensorRecorder
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext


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
    val saver = rememberDocumentSaver { exportNote = it }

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
                                saver.save(TelemetryExporter.fileName("logs", "txt"), "text/plain") { out ->
                                    out.bufferedWriter().apply { filtered.forEach { appendLine(it.rawLine) } }.flush()
                                }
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
    var recordedRows by remember { mutableStateOf(0) }
    val recorder = remember { SensorRecorder(java.io.File(context.cacheDir, "sensor_recording.csv")) }
    var exportNote by remember { mutableStateOf<String?>(null) }
    val saver = rememberDocumentSaver { exportNote = it }

    val sensors by rememberUpdatedState(state.sensors)
    LaunchedEffect(isRecording) {
        if (!isRecording) return@LaunchedEffect
        try {
            withContext(Dispatchers.IO) { recorder.start() }
            snapshotFlow { sensors }.collect { readings ->
                val hasRoom = withContext(Dispatchers.IO) { recorder.add(System.currentTimeMillis(), readings) }
                recordedRows = recorder.rows
                if (!hasRoom) {
                    exportNote = "Recording stopped at 50 MB."
                    isRecording = false
                }
            }
        } catch (e: IOException) {
            exportNote = "Recording stopped: ${e.message}"
            isRecording = false
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { recorder.stop() } }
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
                                recordedRows = 0
                                exportNote = null
                            }
                            isRecording = !isRecording
                        }) {
                            Text(if (isRecording) "Stop Recording ($recordedRows)" else "Record CSV")
                        }
                        if (!isRecording && recordedRows > 0) {
                            Button(onClick = {
                                saver.save(TelemetryExporter.fileName("sensors", "csv"), "text/csv") { recorder.copyTo(it) }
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
fun BluetoothRfScreen(
    state: OmniUiState,
    onToggleBleScan: () -> Unit = {}
) {
    val bt = state.bluetoothRf
    val btPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { }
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (bt.needsBluetoothPermission && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            Button(onClick = {
                                btPermLauncher.launch(
                                    arrayOf(
                                        android.Manifest.permission.BLUETOOTH_SCAN,
                                        android.Manifest.permission.BLUETOOTH_CONNECT
                                    )
                                )
                            }) { Text("Grant Permission") }
                        }
                        Button(onClick = onToggleBleScan) {
                            Text(if (bt.isScanningBle) "Stop BLE Scan (${bt.bleBeacons.size})" else "Scan BLE Beacons")
                        }
                    }
                }
            }
        }
        bt.scanNote?.let { note ->
            item { Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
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
fun GnssScreen(g: com.omnimonitor.app.telemetry.gnss.GnssSnapshot) {
    val locPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Location Permission", if (g.hasLocationPermission) "Granted" else "Needs Access")
                    if (!g.hasLocationPermission) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(onClick = {
                            locPermLauncher.launch(
                                arrayOf(
                                    android.Manifest.permission.ACCESS_FINE_LOCATION,
                                    android.Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }) { Text("Grant Permission") }
                    }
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
                            .semantics {
                                contentDescription = "Sky map: ${g.satellites.size} satellites, ${g.satellites.count { it.usedInFix }} used for the position."
                            }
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
