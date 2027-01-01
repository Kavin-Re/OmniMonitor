package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.qr.QrCodeCard

internal const val ASK_FOR_TIME_LABEL = "Ask for More Time"

/** For a child's own phone that is paired with a parent's. Closed at first, so that going on is not the first idea. */
@Composable
internal fun AskForTime(appLabel: String, scanProblem: String?, onScanPass: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val isPaired = remember {
        ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED || ParentCommandEngine.getPairedSecretBase32(context) != null
    }
    if (!isPaired) return
    var open by remember { mutableStateOf(false) }
    var minutes by remember { mutableIntStateOf(15) }
    var token by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    if (!open) {
        TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(ASK_FOR_TIME_LABEL) }
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(5, 15, 30, 60).forEach { choice ->
                FilterChip(
                    selected = minutes == choice, onClick = { minutes = choice },
                    label = { Text("+${choice}m", maxLines = 1) }, modifier = Modifier.weight(1f)
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onScanPass, modifier = Modifier.weight(1f)) { Text("Scan QR Code") }
            OutlinedButton(
                onClick = {
                    val request = ParentCommandEngine.buildSignedRequest(
                        context, minutes, "Extra time for $appLabel", TrustedTimeClock.now().trustedUtcMs
                    )
                    if (request != null) {
                        FamilyOutbox.send(context, request)
                        token = request
                    }
                    feedback = if (request != null) "Your request for ${minutes}m is on its way. This opens by itself after a yes."
                    else "This phone is not paired yet. Ask your parent in person."
                },
                modifier = Modifier.weight(1f)
            ) { Text("Ask for ${minutes}m") }
        }
        token?.let {
            OutlinedButton(
                onClick = { ShareLinkUtils.shareTokenLink(context, "OmniGuard Time Request (+${minutes}m)", it) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Share Link via WhatsApp / SMS") }
            QrCodeCard(payload = it, label = "The parent's phone scans this to approve", sizeDp = 150.dp)
        }
        (scanProblem ?: feedback)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
