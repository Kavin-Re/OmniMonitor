package com.omnimonitor.app.feature.lockout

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import com.omnimonitor.app.core.qr.QrCodeCard
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.ZonedDateTime

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DevicesScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val meshDao = remember { AppDatabase.getInstance(context).meshDao() }
    val peers by meshDao.observePeers().collectAsState(initial = emptyList())

    var selectedPeer by remember { mutableStateOf<DeviceMeshPeerEntity?>(null) }
    var renameTarget by remember { mutableStateOf<DeviceMeshPeerEntity?>(null) }
    var renameText by remember { mutableStateOf("") }
    var pairingQrToken by remember { mutableStateOf<String?>(null) }
    var activeCommandToken by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var budgetSliderMin by remember { mutableFloatStateOf(90f) }
    var customGuestMins by remember { mutableStateOf("180") }
    var otaUrl by remember { mutableStateOf("") }
    var otaSha256 by remember { mutableStateOf("") }
    var otaVersion by remember { mutableStateOf("2") }
    var countOnlyYoutube by remember { mutableStateOf(GameLockoutCoordinator.isCountOnlyYoutubeEnabled(context)) }

    fun dispatchToPeer(
        peer: DeviceMeshPeerEntity,
        type: ParentCommandType,
        valueMinutes: Int,
        ruleId: String = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
        ttlMs: Long = 60 * 60_000L
    ) {
        val secretB32 = ParentCommandEngine.getPeerSecretBase32(context, peer.peerId)
        if (secretB32.isNullOrBlank()) {
            statusMessage = "Missing pairing secret for ${peer.displayName}."
            return
        }
        val nowUtc = TrustedTimeClock.now().trustedUtcMs
        val seq = ParentCommandEngine.nextParentSequenceForPeer(context, peer.peerId)
        val signed = ParentCommandEngine.signCommand(
            secretBytes = TotpEngine.decodeBase32(secretB32),
            type = type,
            ruleId = ruleId,
            valueMinutes = valueMinutes,
            sequence = seq,
            issuedAtUtc = nowUtc,
            ttlMs = ttlMs
        )
        val token = signed.toTokenString()
        activeCommandToken = token
        P2pSyncQueue.enqueue(context, token)
        WifiP2pSyncManager.triggerImmediateFlush(context)
        scope.launch(Dispatchers.IO) {
            if (RemoteRelayClient.isEnabled(context)) {
                RemoteRelayClient.pushToken(context, token)
            }
            meshDao.enqueueOutbox(
                com.omnimonitor.app.core.database.entity.MeshOutboxEntity(
                    targetPeerId = peer.peerId,
                    payload = token,
                    createdAtUtc = nowUtc,
                    sent = false
                )
            )
        }
        statusMessage = "Dispatched ${type.name} (${valueMinutes}m) to ${peer.displayName}."
    }

    if (renameTarget != null) {
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename Device") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("Display Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    val target = renameTarget ?: return@Button
                    val clean = renameText.trim().ifBlank { target.displayName }
                    scope.launch(Dispatchers.IO) {
                        meshDao.renamePeer(target.peerId, clean)
                    }
                    renameTarget = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            GroupedSection(title = "This Phone (Controller)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(android.os.Build.MODEL.orEmpty().ifBlank { "Controller" }, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Role: ${ParentCommandEngine.getRole(context).name} • Relay: ${if (RemoteRelayClient.isEnabled(context)) "ON" else "OFF"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(onClick = {
                        val b32 = ParentCommandEngine.getPairedSecretBase32(context)
                            ?: TotpEngine.encodeBase32(TotpEngine.generateSecretBytes(20)).also {
                                ParentCommandEngine.setPairedSecretBase32(context, it)
                            }
                        val pairId = ParentCommandEngine.getPairId(context)
                        val cert = WifiP2pSyncManager.getOrCreateLocalCertFingerprintSha256Hex()
                        val offer = FamilyTrustAndPairing.createExpiringPairingOffer(
                            pairId = pairId,
                            secretBase32 = b32,
                            nowUtcMs = TrustedTimeClock.now().trustedUtcMs,
                            certFingerprintSha256 = cert
                        )
                        pairingQrToken = offer.qrPayload
                        statusMessage = "Scan this QR on the other phone to pair (PIN: ${offer.pin6Digit})."
                    }) { Text("+ Pair New Device") }
                }
                if (pairingQrToken != null) {
                    Spacer(Modifier.height(8.dp))
                    QrCodeCard(
                        payload = pairingQrToken!!,
                        label = "Scan on paired phone (valid 5m)",
                        sizeDp = 180.dp
                    )
                }
            }
        }

        if (statusMessage != null) {
            item {
                Text(statusMessage!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        item {
            Text("Paired Devices (${peers.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }

        if (peers.isEmpty()) {
            item {
                GroupedSection(title = "No Paired Phones Yet") {
                    Text(
                        "Tap '+ Pair New Device' above and scan the QR code on your child or guest phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        items(peers, key = { it.peerId }) { peer ->
            val isSelected = selectedPeer?.peerId == peer.peerId
            GroupedSection(title = peer.displayName) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("ID: ${peer.peerId} • Role: ${peer.role}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "Status: ${peer.status} • Cycle: ${peer.lastSyncedCycleKey ?: "—"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    StatusPill(
                        text = if (isSelected) "Selected" else peer.status.take(16),
                        tone = if (isSelected) StatusTone.GOOD else StatusTone.MUTED
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { selectedPeer = peer }) {
                        Text(if (isSelected) "Configuring" else "Configure")
                    }
                    OutlinedButton(onClick = {
                        renameTarget = peer
                        renameText = peer.displayName
                    }) { Text("Rename") }
                    OutlinedButton(onClick = {
                        scope.launch(Dispatchers.IO) {
                            meshDao.deletePeer(peer.peerId)
                            ParentCommandEngine.removePeerSecrets(context, peer.peerId)
                            withContext(Dispatchers.Main) {
                                if (selectedPeer?.peerId == peer.peerId) selectedPeer = null
                                statusMessage = "Removed ${peer.displayName}."
                            }
                        }
                    }) { Text("Remove") }
                }
            }
        }

        val activePeer = selectedPeer
        if (activePeer != null) {
            item {
                GroupedSection(title = "Configure: ${activePeer.displayName}") {
                    Text("Role & Local Mode", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = activePeer.role == DeviceRole.CHILD_MANAGED.name,
                            onClick = { dispatchToPeer(activePeer, ParentCommandType.SET_ROLE_CHILD, 0) },
                            label = { Text("Child Managed") }
                        )
                        FilterChip(
                            selected = false,
                            onClick = { dispatchToPeer(activePeer, ParentCommandType.START_GUEST_VISIT, 24 * 60) },
                            label = { Text("Guest Visit") }
                        )
                        FilterChip(
                            selected = false,
                            onClick = { dispatchToPeer(activePeer, ParentCommandType.UNLOCK_ALL, 0) },
                            label = { Text("Solo / Pause") }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Count YouTube Only (Never Close)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Switch(
                            checked = countOnlyYoutube,
                            onCheckedChange = { on ->
                                countOnlyYoutube = on
                                GameLockoutCoordinator.setCountOnlyYoutubeEnabled(context, on)
                            }
                        )
                    }

                    Spacer(Modifier.height(6.dp))
                    Text("1-Tap Guest Visit Presets", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = {
                            val nowZ = ZonedDateTime.now()
                            val target22 = nowZ.withHour(22).withMinute(0).withSecond(0)
                            val end = if (target22.isAfter(nowZ)) target22 else target22.plusDays(1)
                            val mins = Duration.between(nowZ, end).toMinutes().toInt().coerceAtLeast(30)
                            dispatchToPeer(activePeer, ParentCommandType.START_GUEST_VISIT, mins)
                        }) { Text("Today 22:00") }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.START_GUEST_VISIT, 24 * 60) }) { Text("Tomorrow") }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.START_GUEST_VISIT, 48 * 60) }) { Text("Weekend") }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.START_GUEST_VISIT, 7 * 24 * 60) }) { Text("7 Days") }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.END_GUEST_VISIT, 0) }) { Text("End Visit") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = customGuestMins,
                            onValueChange = { customGuestMins = it.filter(Char::isDigit).take(5) },
                            label = { Text("Custom minutes") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            val mins = (customGuestMins.toIntOrNull() ?: 180).coerceIn(1, 43_200)
                            dispatchToPeer(activePeer, ParentCommandType.START_GUEST_VISIT, mins)
                        }) { Text("Start Custom") }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text("Daily Budget (${budgetSliderMin.toInt()}m / day)", fontWeight = FontWeight.SemiBold)
                    Slider(
                        value = budgetSliderMin,
                        onValueChange = { budgetSliderMin = it },
                        valueRange = 0f..240f,
                        steps = 15
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = { dispatchToPeer(activePeer, ParentCommandType.SET_BUDGET, budgetSliderMin.toInt()) }) {
                            Text("Set ${budgetSliderMin.toInt()}m")
                        }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.GRANT_PASS, 15) }) {
                            Text("Grant +15m")
                        }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.LOCK_NOW, 0) }) {
                            Text("Lock Now")
                        }
                        OutlinedButton(onClick = { dispatchToPeer(activePeer, ParentCommandType.UNLOCK_ALL, 0) }) {
                            Text("Unlock All")
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text("Maintenance & OTA", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = otaUrl,
                        onValueChange = { otaUrl = it },
                        label = { Text("OTA APK URL (HTTPS)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = otaSha256,
                            onValueChange = { otaSha256 = it },
                            label = { Text("SHA-256") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = otaVersion,
                            onValueChange = { otaVersion = it.filter(Char::isDigit) },
                            label = { Text("Ver") },
                            singleLine = true,
                            modifier = Modifier.weight(0.4f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val ver = otaVersion.toIntOrNull() ?: 2
                            if (otaUrl.isNotBlank() && otaSha256.isNotBlank()) {
                                OtaUpdateManager.stageMetadata(context, otaUrl, otaSha256, ver.toLong())
                            }
                            dispatchToPeer(activePeer, ParentCommandType.OTA_UPDATE, ver)
                        }) { Text("Push OTA Update") }
                        OutlinedButton(onClick = {
                            dispatchToPeer(activePeer, ParentCommandType.RELEASE_DEVICE_OWNER, 1)
                        }) { Text("Release Device Owner") }
                    }

                    if (activeCommandToken != null) {
                        Spacer(Modifier.height(8.dp))
                        QrCodeCard(
                            payload = activeCommandToken!!,
                            label = "Offline / Dormant Fallback QR",
                            sizeDp = 160.dp
                        )
                        OutlinedButton(
                            onClick = {
                                ShareLinkUtils.shareTokenLink(context, "OmniMonitor Remote Command", activeCommandToken!!)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Share Link (omnimonitor://sync)") }
                    }
                }
            }
        }
    }
}
