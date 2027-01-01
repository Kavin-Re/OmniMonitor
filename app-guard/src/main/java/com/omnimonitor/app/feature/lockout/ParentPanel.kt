package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val PARENT_PANEL_OPEN_LABEL = "Parent? Add Time or Unlock"

/** Which lock the panel opens, and what may be given there. */
internal data class ParentPanelTarget(
    val ruleId: String,
    val packageName: String,
    val grants: List<ParentGrant>,
    /** Chosen already when the panel opens. Null on a page that a child sees, which then starts without the number keys. */
    val suggested: ParentGrant? = null,
    /** Why extra minutes alone would open nothing now, or null when they do. */
    val extraTimeBlockedBy: String? = null
)

/**
 * One choice, one code, one button. Every choice says what it does before the code is typed, and extra time shows first
 * where today's time went.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ParentPanel(
    target: ParentPanelTarget,
    onGranted: (ParentGrant) -> Unit,
    startOpen: Boolean,
    codeLabel: String = "PIN or 6-digit code",
    hint: String? = null,
    /** Asks for the owner's finger and runs the action when it was right. Null where fingers are shared. */
    askFingerprint: ((onConfirmed: () -> Unit, onError: (String) -> Unit) -> Unit)? = null
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf(startOpen) }
    var picked by rememberSaveable(target.packageName) { mutableStateOf<ParentGrant?>(null) }
    var session by rememberSaveable { mutableStateOf(AdultSessionDuration.UNTIL_CLOSE) }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    // The parent may leave with Home, the power button or for a call. The code must not wait for the next person.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }

    if (!open) {
        TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(PARENT_PANEL_OPEN_LABEL) }
        return
    }
    fun isPossible(grant: ParentGrant) = grant.addsMinutes == 0 || target.extraTimeBlockedBy == null
    val grant = picked?.takeIf { it in target.grants && isPossible(it) } ?: target.suggested?.takeIf(::isPossible)
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(picked) {
        if (picked == null) return@LaunchedEffect
        // More than once, because the page grows while it scrolls: first the number keys, then the loaded breakdown.
        repeat(3) {
            delay(120L)
            bringIntoView.bringIntoView()
        }
    }

    fun run(grant: ParentGrant, action: suspend (Context) -> TotpChallengeOutcome) {
        if (checking) return
        checking = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { action(context) }
            checking = false
            code = ""
            error = outcome.message.takeIf { !outcome.authorized }
            if (!outcome.authorized) return@launch
            if (grant == ParentGrant.PARENT_MODE) confirmParentMode(context)
            onGranted(grant)
        }
    }
    fun submit(grant: ParentGrant) {
        val entered = code
        run(grant) { grantWithCode(it, target.ruleId, target.packageName, entered, grant, "lock_screen", session) }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "For a parent", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() }
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            target.grants.forEach { choice ->
                FilterChip(
                    selected = grant == choice, enabled = isPossible(choice), onClick = { picked = choice },
                    label = { Text(choice.chip) }
                )
            }
        }
        if (grant == null) {
            Text(
                listOfNotNull("Tap a choice. The PIN comes next.", target.extraTimeBlockedBy).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@Column
        }
        if (grant.addsMinutes > 0) UsedToday(target.ruleId)
        if (grant == ParentGrant.THIS_APP) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AdultSessionDuration.entries.forEach { choice ->
                    FilterChip(selected = session == choice, onClick = { session = choice }, label = { Text(choice.label) })
                }
            }
        }
        Text(
            listOfNotNull(grant.effect, target.extraTimeBlockedBy).joinToString("\n"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        OwnerCodeField(code, { code = it }, PARENT_MODE_INPUT_TAG, onDone = { submit(grant) }, label = codeLabel)
        error?.let {
            Text(
                it, style = MaterialTheme.typography.bodySmall, color = LocalOmniSemanticColors.current.warning,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
        }
        Button(
            enabled = code.isNotBlank() && !checking, onClick = { submit(grant) },
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(bringIntoView)
        ) {
            Text(grant.button)
        }
        if (askFingerprint != null && grant != ParentGrant.PARENT_MODE) {
            OutlinedButton(
                enabled = !checking,
                onClick = {
                    askFingerprint({
                        run(grant) { ctx ->
                            val problem = applyGrant(ctx, target.ruleId, target.packageName, grant, "owner_biometric", session)
                            TotpChallengeOutcome(problem == null, message = problem.orEmpty())
                        }
                    }, { error = it })
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Use Fingerprint Instead") }
        }
    }
}
