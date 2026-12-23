package com.omnimonitor.app.feature.timeline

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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.export.TelemetryExporter
import com.omnimonitor.app.core.timeline.BetweenWindowSummary
import com.omnimonitor.app.ui.components.KeyValueRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimelineScreen(
    summary: BetweenWindowSummary,
    onSelectHoursWindow: (Int) -> Unit,
    onSelectCustomRange: (Long, Long) -> Unit,
    onAddNote: (String) -> Unit = {}
) {
    var selectedHours by remember { mutableIntStateOf(6) }
    var isCustomMode by remember { mutableStateOf(false) }
    var customStartUtc by remember(summary.startUtc) { mutableLongStateOf(summary.startUtc) }
    var customEndUtc by remember(summary.endUtc) { mutableLongStateOf(summary.endUtc) }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    var noteInput by remember { mutableStateOf("") }
    val context = LocalContext.current
    val fmt = remember { SimpleDateFormat("MMM dd HH:mm:ss", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Between X and Y Inspector",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 6, 24, 168).forEach { hours ->
                    val label = if (hours == 168) "Last 7d" else "Last ${hours}h"
                    FilterChip(
                        selected = !isCustomMode && selectedHours == hours,
                        onClick = {
                            isCustomMode = false
                            selectedHours = hours
                            onSelectHoursWindow(hours)
                        },
                        label = { Text(label) }
                    )
                }
                FilterChip(
                    selected = isCustomMode,
                    onClick = { isCustomMode = !isCustomMode },
                    label = { Text("Custom X–Y") }
                )
            }
        }

        if (isCustomMode) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Adjust X (Start) & Y (End)", fontWeight = FontWeight.SemiBold)
                        Text("X: ${fmt.format(Date(customStartUtc))}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                customStartUtc -= 3_600_000L
                                onSelectCustomRange(customStartUtc, customEndUtc)
                            }) { Text("-1h") }
                            OutlinedButton(onClick = {
                                customStartUtc -= 900_000L
                                onSelectCustomRange(customStartUtc, customEndUtc)
                            }) { Text("-15m") }
                            OutlinedButton(onClick = {
                                customStartUtc = (customStartUtc + 900_000L).coerceAtMost(customEndUtc)
                                onSelectCustomRange(customStartUtc, customEndUtc)
                            }) { Text("+15m") }
                        }
                        Text("Y: ${fmt.format(Date(customEndUtc))}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                customEndUtc = (customEndUtc - 3_600_000L).coerceAtLeast(customStartUtc)
                                onSelectCustomRange(customStartUtc, customEndUtc)
                            }) { Text("-1h") }
                            OutlinedButton(onClick = {
                                customEndUtc = System.currentTimeMillis()
                                onSelectCustomRange(customStartUtc, customEndUtc)
                            }) { Text("Now") }
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Window Start", fmt.format(Date(summary.startUtc)))
                    KeyValueRow("Window End", fmt.format(Date(summary.endUtc)))
                    KeyValueRow(
                        "Battery Change",
                        summary.batteryDeltaPercent?.let { "${if (it >= 0) "+" else ""}$it% (${summary.batteryStartPercent}% → ${summary.batteryEndPercent}%)" }
                            ?: "Insufficient samples"
                    )
                    KeyValueRow("Distinct Apps Opened", summary.distinctAppsOpened.size.toString())
                    KeyValueRow("Screen Unlocks", summary.screenUnlockCount.toString())
                    KeyValueRow("Notifications", summary.notificationCount.toString())
                    KeyValueRow("Notif → Unlock (<2m)", summary.notificationsFollowedByUnlock.toString())
                    KeyValueRow("Hotspot Events", summary.hotspotEventsCount.toString())
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val file = TelemetryExporter.exportTimelineCsv(context, summary.events)
                            exportStatus = "Saved CSV: ${file.name}"
                        }) { Text("Export CSV") }
                        OutlinedButton(onClick = {
                            val file = TelemetryExporter.exportTimelineJson(context, summary.events)
                            exportStatus = "Saved JSON: ${file.name}"
                        }) { Text("Export JSON") }
                    }
                    exportStatus?.let { status ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = noteInput,
                        onValueChange = { noteInput = it },
                        label = { Text("Add Timeline Note") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(onClick = {
                        if (noteInput.isNotBlank()) {
                            onAddNote(noteInput.trim())
                            noteInput = ""
                        }
                    }) { Text("Save Note to Timeline") }
                }
            }
        }

        if (summary.distinctAppsOpened.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("Apps Used in Window", fontWeight = FontWeight.SemiBold)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = summary.distinctAppsOpened.joinToString(", "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item {
            Text(
                text = "Unified Event Feed (${summary.events.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }

        items(summary.events) { ev ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow("${ev.eventType} • ${ev.source}", fmt.format(Date(ev.timestampUtc)))
                    Text(ev.summary, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "boot=${ev.bootId.take(8)} • mono=${ev.elapsedRealtimeMs}ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
