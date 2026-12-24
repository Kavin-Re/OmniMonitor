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
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone

enum class PaletteActionType {
    NAVIGATE,
    MARK_MOMENT,
    TOGGLE_HUD,
    RUN_HEALTH_PROBE,
    OPEN_DOSSIER
}

data class PaletteResult(
    val id: String,
    val title: String,
    val subtitle: String,
    val targetRoute: String,
    val pinnable: Boolean = true,
    val actionType: PaletteActionType = PaletteActionType.NAVIGATE,
    val actionArg: String? = null,
    val badge: String? = null
)

object CommandPaletteSearch {
    private val hubTargets = listOf(
        PaletteResult("hub_timeline", "Between X & Y Inspector", "Unified phone activity replay", "timeline"),
        PaletteResult("hub_hotspot", "Hotspot & Tethering", "AP state vs UID_TETHERING accounting", "hotspot"),
        PaletteResult("hub_dataplan", "Data Plans & Quotas", "Billing cycle & 80%/100% alerts", "dataplan"),
        PaletteResult("hub_forensics", "Privacy & Forensics Lab", "Cam/Mic, Deep Sleep, ExitInfo, EXIF/URL, 16KB ELF", "forensics"),
        PaletteResult("hub_tools", "Diagnostics & Active Tools Hub", "Self-test, HUD, Net C1, Snapshots, APK Export", "tools_hub"),
        PaletteResult("hub_lockout", "Game Lockout & Focus Guard", "Pooled budgets, TOTP, Parent ↔ Child sync", "lockout"),
        PaletteResult("hub_settings", "Settings & API Diagnostics", "Theme, Capabilities, Shizuku, Encrypted Backup", "settings")
    )

    private val quickVerbs = listOf(
        PaletteResult(
            id = "verb_focus",
            title = "Start Focus / Game Guard",
            subtitle = "Jump to 1-tap focus presets & pooled game limits",
            targetRoute = "lockout",
            pinnable = false,
            badge = "ACTION"
        ),
        PaletteResult(
            id = "verb_mark",
            title = "Mark Moment in Timeline",
            subtitle = "Drop a timestamped note in Between X & Y",
            targetRoute = "timeline",
            pinnable = false,
            actionType = PaletteActionType.MARK_MOMENT,
            badge = "MARK"
        ),
        PaletteResult(
            id = "verb_hud",
            title = "Toggle 1Hz Floating HUD",
            subtitle = "Start or stop live speed & battery overlay",
            targetRoute = "tools_hub",
            pinnable = false,
            actionType = PaletteActionType.TOGGLE_HUD,
            badge = "HUD"
        ),
        PaletteResult(
            id = "verb_probe",
            title = "Run Internet Health Probe",
            subtitle = "Measure DNS, TCP, HTTPS latency & link interfaces",
            targetRoute = "radio",
            pinnable = false,
            actionType = PaletteActionType.RUN_HEALTH_PROBE,
            badge = "PROBE"
        ),
        PaletteResult(
            id = "verb_block",
            title = "Block App Network (Firewall)",
            subtitle = "Manage per-app local VPN block rules",
            targetRoute = "firewall",
            pinnable = false,
            badge = "BLOCK"
        ),
        PaletteResult(
            id = "verb_export",
            title = "Export Timeline Report",
            subtitle = "Generate CSV, HTML or Markdown device report",
            targetRoute = "timeline",
            pinnable = false,
            badge = "EXPORT"
        )
    )

    fun search(
        query: String,
        events: List<TimelineEvent>,
        apps: List<Pair<String, String>> = emptyList()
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

        val matchedVerbs = if (q.isEmpty()) quickVerbs.take(4) else quickVerbs.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.subtitle.contains(q, ignoreCase = true) ||
                (it.badge?.contains(q, ignoreCase = true) == true)
        }

        val matchedModules = if (q.isEmpty()) moduleItems else moduleItems.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.subtitle.contains(q, ignoreCase = true) ||
                it.targetRoute.contains(q, ignoreCase = true)
        }

        val matchedApps = if (q.length < 2) emptyList() else {
            apps.filter { (label, pkg) ->
                label.contains(q, ignoreCase = true) || pkg.contains(q, ignoreCase = true)
            }.take(6).map { (label, pkg) ->
                PaletteResult(
                    id = "app_$pkg",
                    title = label,
                    subtitle = "App Dossier • $pkg",
                    targetRoute = "dossier/$pkg",
                    pinnable = false,
                    actionType = PaletteActionType.OPEN_DOSSIER,
                    actionArg = pkg,
                    badge = "APP"
                )
            }
        }

        val matchedEvents = if (q.isEmpty()) emptyList() else {
            events.filter {
                it.summary.contains(q, ignoreCase = true) || it.eventType.contains(q, ignoreCase = true)
            }.take(8).map { ev ->
                PaletteResult(
                    id = "ev_${ev.id}",
                    title = ev.summary,
                    subtitle = "${ev.eventType} • ${ev.source}",
                    targetRoute = "timeline",
                    pinnable = false
                )
            }
        }
        return matchedVerbs + matchedApps + matchedModules + matchedEvents
    }
}

@Composable
fun CommandPaletteDialog(
    events: List<TimelineEvent>,
    apps: List<Pair<String, String>> = emptyList(),
    pinnedRoutes: Set<String>,
    onDismiss: () -> Unit,
    onNavigate: (String) -> Unit,
    onExecuteAction: (PaletteResult) -> Unit = { onNavigate(it.targetRoute) },
    onTogglePin: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val results = remember(query, events, apps) { CommandPaletteSearch.search(query, events, apps) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Command Palette") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search apps, tools, or focus/mark/hud/probe…") },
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
                                    onExecuteAction(item)
                                    onDismiss()
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (item.badge != null) {
                                StatusPill(text = item.badge, tone = StatusTone.INFO)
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
