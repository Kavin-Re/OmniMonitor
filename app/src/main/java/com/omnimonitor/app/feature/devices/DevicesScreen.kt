package com.omnimonitor.app.feature.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
fun DevicesScreen(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { AppDatabase.getInstance(context) }
    val meshDao = remember { db.meshDao() }
    val peers by meshDao.observePeers().collectAsState(initial = emptyList())

    var renamePeer by remember { mutableStateOf<DeviceMeshPeerEntity?>(null) }
    var renameText by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    renamePeer?.let { peer ->
        AlertDialog(
            onDismissRequest = { renamePeer = null },
            title = { Text("Rename Device") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("Device name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val clean = renameText.trim()
                    if (clean.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) { meshDao.renamePeer(peer.peerId, clean) }
                    }
                    renamePeer = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamePeer = null }) { Text("Cancel") }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            GroupedSection(title = "This Device (Workstation Node)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) • ${peers.size} paired peer(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    StatusPill("Monitor", StatusTone.GOOD)
                }
                statusMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (peers.isEmpty()) {
            item {
                GroupedSection(title = "Paired Mesh & Workstation Devices") {
                    Text(
                        "No peer devices registered yet. Use Settings → Web Companion (127.0.0.1 or Tailscale) to inspect this device from your Linux workstation.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        items(peers, key = { it.peerId }) { peer ->
            GroupedSection(title = peer.displayName) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Role: ${peer.role} • Status: ${peer.status}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "Peer ID: ${peer.peerId.take(12)} • Last cycle: ${peer.lastSyncedCycleKey ?: "Never"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            renameText = peer.displayName
                            renamePeer = peer
                        }) { Text("Rename") }
                        OutlinedButton(onClick = {
                            scope.launch(Dispatchers.IO) { meshDao.deletePeer(peer.peerId) }
                            statusMessage = "Removed ${peer.displayName}"
                        }) { Text("Remove") }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}
