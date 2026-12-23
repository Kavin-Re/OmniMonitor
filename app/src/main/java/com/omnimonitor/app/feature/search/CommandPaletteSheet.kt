package com.omnimonitor.app.feature.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.MonitorCategory
import com.omnimonitor.app.core.timeline.TimelineEvent

data class PaletteResult(
    val id: String,
    val title: String,
    val subtitle: String,
    val targetRoute: String,
    val pinnable: Boolean = true
)

object CommandPaletteSearch {
    private val hubTargets = listOf(
        PaletteResult("hub_timeline", "Between X & Y Inspector", "Unified phone activity replay", "timeline"),
        PaletteResult("hub_hotspot", "Hotspot & Tethering", "AP state vs UID_TETHERING accounting", "hotspot"),
        PaletteResult("hub_dataplan", "Data Plans & Quotas", "Billing cycle & 80%/100% alerts", "dataplan"),
        PaletteResult("hub_forensics", "Privacy & Forensics Lab", "Cam/Mic, Deep Sleep, ExitInfo, EXIF/URL, 16KB ELF", "forensics"),
        PaletteResult("hub_settings", "Settings & API Diagnostics", "Capabilities, Shizuku, Failure Detectors", "settings")
    )

    fun search(
        query: String,
        events: List<TimelineEvent>
    ): List<PaletteResult> {
        val q = query.trim()
        val moduleItems = MonitorCategory.entries.map {
            PaletteResult(
                id = "cat_${it.route}",
                title = it.title,
                subtitle = "${it.subtitle} (${it.inspiration})",
                targetRoute = it.route,
                pinnable = true
            )
        } + hubTargets

        val matchedModules = if (q.isEmpty()) moduleItems else moduleItems.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.subtitle.contains(q, ignoreCase = true) ||
                it.targetRoute.contains(q, ignoreCase = true)
        }

        val matchedEvents = if (q.isEmpty()) emptyList() else {
            events.filter {
                it.summary.contains(q, ignoreCase = true) || it.eventType.contains(q, ignoreCase = true)
            }.take(10).map { ev ->
                PaletteResult(
                    id = "ev_${ev.id}",
                    title = ev.summary,
                    subtitle = "${ev.eventType} • ${ev.source}",
                    targetRoute = "timeline",
                    pinnable = false
                )
            }
        }
        return matchedModules + matchedEvents
    }
}

@Composable
fun CommandPaletteDialog(
    events: List<TimelineEvent>,
    pinnedRoutes: Set<String>,
    onDismiss: () -> Unit,
    onNavigate: (String) -> Unit,
    onTogglePin: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val results = remember(query, events) { CommandPaletteSearch.search(query, events) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Command Palette") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search modules, settings, events...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(results, key = { it.id }) { item ->
                        val isPinned = item.targetRoute in pinnedRoutes
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onNavigate(item.targetRoute)
                                    onDismiss()
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (item.pinnable) {
                                IconButton(onClick = { onTogglePin(item.targetRoute) }) {
                                    Icon(
                                        imageVector = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                                        contentDescription = if (isPinned) "Unpin from Today" else "Pin to Today",
                                        tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
