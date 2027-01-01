package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** For apps that both parent and child use: the child's choice first, then one quiet line for the parent. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharedChooserContent(
    pkgName: String,
    ruleId: String,
    remainingMin: Int,
    isResting: Boolean,
    offersParentMode: Boolean,
    onDone: () -> Unit,
    onLeave: () -> Unit,
    onScanPass: () -> Unit,
    onBrowseNormally: (() -> Unit)? = null,
    extraTimeBlockedBy: String? = null
) {
    val context = LocalContext.current.applicationContext
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!isResting && remainingMin > 0) {
            // A choice longer than the time that is left would be a promise nobody can keep.
            val choices = listOf(5, 15, 30).filter { it < remainingMin } + null
            var minutes by rememberSaveable(pkgName) { mutableStateOf(15.takeIf { it in choices }) }
            var pauseSec by rememberSaveable(pkgName) {
                mutableIntStateOf(if (GameLockoutCoordinator.mindfulPauseEnabled) 5 else 0)
            }
            LaunchedEffect(pauseSec) {
                if (pauseSec > 0) {
                    delay(1_000L)
                    pauseSec -= 1
                }
            }
            Text("How long do you want to use it?", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                choices.forEach { choice ->
                    FilterChip(
                        selected = minutes == choice,
                        onClick = { minutes = choice },
                        label = { Text(choice?.let { "$it min" } ?: "All my time") }
                    )
                }
            }
            Button(
                enabled = pauseSec == 0,
                onClick = {
                    SharedAppSessionManager.startChildCountedSession(targetKey = pkgName, intentionMinutes = minutes)
                    onDone()
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (pauseSec > 0) "Open in ${pauseSec}s" else "Open (${remainingMin}m left today)") }
        } else if (ParentCommandEngine.getPairedSecretBase32(context) != null) {
            var sent by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !sent,
                    onClick = {
                        val label = GameLockoutCoordinator.getHumanAppLabel(context, pkgName)
                        ParentCommandEngine.buildSignedRequest(
                            context, 15, "Extra time for $label", TrustedTimeClock.now().trustedUtcMs
                        )?.let {
                            FamilyOutbox.send(context, it)
                            sent = true
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (sent) "Request Sent" else "Ask for 15m") }
                OutlinedButton(onClick = onScanPass, modifier = Modifier.weight(1f)) { Text("Scan QR Code") }
            }
        }
        onBrowseNormally?.let { UseBrowserNormallyButton(it, isMain = isResting) }
        OutlinedButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
        ParentPanel(
            target = ParentPanelTarget(
                ruleId = ruleId,
                packageName = pkgName,
                grants = listOfNotNull(
                    ParentGrant.PARENT_MODE.takeIf { offersParentMode }, ParentGrant.THIS_APP,
                    ParentGrant.ADD_15, ParentGrant.ADD_30, ParentGrant.PASS_15.takeIf { isResting }
                ),
                suggested = if (offersParentMode) ParentGrant.PARENT_MODE else ParentGrant.THIS_APP,
                extraTimeBlockedBy = extraTimeBlockedBy
            ),
            startOpen = false,
            onGranted = { grant ->
                // Time for the child: the child's session starts at once, without asking how long.
                if (grant != ParentGrant.PARENT_MODE && grant != ParentGrant.THIS_APP) {
                    SharedAppSessionManager.startChildCountedSession(pkgName)
                }
                onDone()
            }
        )
    }
}
