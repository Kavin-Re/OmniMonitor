package com.omnimonitor.app.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.core.monitoring.FailureDetection
import com.omnimonitor.app.core.shizuku.ShizukuBridge
import com.omnimonitor.app.core.shizuku.ShizukuStatus
import com.omnimonitor.app.core.web.WebCompanionState
import com.omnimonitor.app.ui.components.KeyValueRow

@Composable
fun SettingsScreen(
    diagnostics: List<ApiDiagnosticItem>,
    failures: List<FailureDetection> = emptyList(),
    coverage: List<CoverageLedgerEntity> = emptyList(),
    bootSessions: List<BootSessionEntity> = emptyList(),
    settings: DataPlanSettings,
    shizuku: ShizukuStatus = ShizukuStatus(),
    webCompanion: WebCompanionState = WebCompanionState(),
    onToggleNotificationTitles: (Boolean) -> Unit,
    onToggleWebCompanion: (Boolean) -> Unit = {}
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Notification Privacy Tiers",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Package name, timestamp, and category are stored by default. Notification bodies are never stored.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Store notification titles (opt-in)")
                        Switch(
                            checked = settings.storeNotificationTitles,
                            onCheckedChange = onToggleNotificationTitles
                        )
                    }
                    KeyValueRow("Retention", "${settings.notificationRetentionDays} days")
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Extended Diagnostics (Shizuku)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    KeyValueRow(
                        "Status",
                        when {
                            shizuku.hasPermission -> "Authorized"
                            shizuku.isBinderAlive -> "Running (Needs Permission)"
                            shizuku.isInstalled -> "Installed (Stopped)"
                            else -> "Not Installed"
                        }
                    )
                    if (shizuku.isBinderAlive && !shizuku.hasPermission) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(onClick = { ShizukuBridge.requestPermission() }) {
                            Text("Grant Shizuku Access")
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Web Companion & Automation Contract",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    KeyValueRow(
                        "Companion Server",
                        if (webCompanion.isRunning) "${webCompanion.bindHost}:${webCompanion.port}" else "Stopped"
                    )
                    if (webCompanion.isRunning) {
                        Text(
                            text = "Bearer: ${webCompanion.ephemeralToken.take(16)}... (256-bit ephemeral)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Button(onClick = { onToggleWebCompanion(false) }) {
                        Text(if (webCompanion.isRunning) "Stop Web Companion" else "Start Localhost Companion (127.0.0.1)")
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Automation: com.omnimonitor.app.ACTION_GET_SNAPSHOT / ACTION_TOGGLE_LIVE_MONITOR",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Text(
                text = "API Diagnostics (Live Device Capabilities)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }

        items(diagnostics) { item ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(
                        item.name,
                        when (item.state) {
                            CapabilityState.AVAILABLE -> "AVAILABLE"
                            CapabilityState.NEEDS_ACCESS -> "NEEDS ACCESS"
                            CapabilityState.RESTRICTED -> "RESTRICTED"
                            CapabilityState.UNAVAILABLE -> "UNAVAILABLE"
                        }
                    )
                    Text(
                        text = "${item.category} • ${item.detail}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (failures.isNotEmpty()) {
            item {
                Text(
                    text = "Failure Detectors (${failures.size} active)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(failures) { f ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow(f.code.name, if (f.recoverable) "Recoverable" else "Critical")
                        Text(f.message, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (coverage.isNotEmpty()) {
            item {
                Text(
                    text = "Coverage Ledger (${coverage.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(coverage.take(10)) { c ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow(c.collectorName, c.status)
                        Text(c.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (bootSessions.isNotEmpty()) {
            item {
                Text(
                    text = "Boot Sessions (${bootSessions.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(bootSessions.take(5)) { b ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow("Boot #${b.bootCount}", b.bootId.take(12))
                    }
                }
            }
        }
    }
}
