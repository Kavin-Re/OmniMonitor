package com.omnimonitor.app.feature.dossier

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.ui.components.KeyValueRow

sealed class CapabilityResult<out T> {
    data class Available<T>(val data: T) : CapabilityResult<T>()
    data class Restricted(val reason: String) : CapabilityResult<Nothing>()
}

data class AppDossierModel(
    val packageName: String,
    val appName: String,
    val usage24h: CapabilityResult<Long>,
    val network24h: CapabilityResult<Pair<Long, Long>>, // fg, bg
    val storageBytes: CapabilityResult<Long>,
    val dangerousPermCount: Int,
    val exportedCount: Int,
    val estimatedDrainScore: Int
)

object AppDossierBuilder {
    fun build(packageName: String, state: OmniUiState): AppDossierModel {
        val priv = state.privacyReports.firstOrNull { it.packageName == packageName }
        val usage = state.screenTime.apps.firstOrNull { it.packageName == packageName }
        val net = state.network.topApps.firstOrNull { it.packageName == packageName }
        val stor = state.storage.topApps.firstOrNull { it.packageName == packageName }

        val usageRes = if (state.screenTime.hasPermission) {
            CapabilityResult.Available(usage?.foregroundTimeMs ?: 0L)
        } else CapabilityResult.Restricted("Needs Usage Access")

        val netRes = if (state.network.hasUsagePermission) {
            CapabilityResult.Available((net?.foregroundBytes ?: 0L) to (net?.backgroundBytes ?: 0L))
        } else CapabilityResult.Restricted("Needs Usage Access")

        val storRes = if (stor != null) {
            CapabilityResult.Available(stor.totalBytes)
        } else CapabilityResult.Restricted("Not in top storage apps / Needs Usage Access")

        val drainScore = (((usage?.foregroundTimeMs ?: 0L) / 600_000L) +
            ((net?.backgroundBytes ?: 0L) / (5L * 1024L * 1024L))).toInt().coerceIn(0, 100)

        return AppDossierModel(
            packageName = packageName,
            appName = priv?.appName ?: usage?.appName ?: net?.appName ?: packageName,
            usage24h = usageRes,
            network24h = netRes,
            storageBytes = storRes,
            dangerousPermCount = priv?.dangerousPermissions?.size ?: 0,
            exportedCount = priv?.totalExportedComponents ?: 0,
            estimatedDrainScore = drainScore
        )
    }
}

@Composable
fun AppDossierScreen(
    packageName: String,
    state: OmniUiState
) {
    val dossier = AppDossierBuilder.build(packageName, state)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(dossier.appName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(dossier.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(8.dp))
                    KeyValueRow("Est. Drain Attribution Score", "${dossier.estimatedDrainScore} / 100")
                    KeyValueRow(
                        "24h Screen Time",
                        when (val u = dossier.usage24h) {
                            is CapabilityResult.Available -> FormatUtils.formatDuration(u.data)
                            is CapabilityResult.Restricted -> u.reason
                        }
                    )
                    KeyValueRow(
                        "24h Network (Fg / Bg)",
                        when (val n = dossier.network24h) {
                            is CapabilityResult.Available -> "${FormatUtils.formatBytes(n.data.first)} / ${FormatUtils.formatBytes(n.data.second)}"
                            is CapabilityResult.Restricted -> n.reason
                        }
                    )
                    KeyValueRow(
                        "App Storage",
                        when (val s = dossier.storageBytes) {
                            is CapabilityResult.Available -> FormatUtils.formatBytes(s.data)
                            is CapabilityResult.Restricted -> s.reason
                        }
                    )
                    KeyValueRow("Dangerous Permissions", dossier.dangerousPermCount.toString())
                    KeyValueRow("Exported Components", dossier.exportedCount.toString())
                }
            }
        }
    }
}
