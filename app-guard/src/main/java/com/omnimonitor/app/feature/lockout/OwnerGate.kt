package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.omnimonitor.app.core.database.dao.LockDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs protected actions only with an owner session, and asks for the PIN or code when there is none. */
@Stable
class OwnerGateState internal constructor(
    private val context: Context,
    internal val dao: LockDao,
    private val scope: CoroutineScope
) {
    internal class PendingAction(val label: String, val run: () -> Unit)

    internal var pending by mutableStateOf<PendingAction?>(null)

    /** [label] names the change for the PIN dialog and the lock history, for example "Turn off Night Quiet". */
    fun require(label: String, action: () -> Unit) {
        scope.launch {
            if (withContext(Dispatchers.IO) { OwnerAuth.isAuthorized(context, dao) }) {
                perform(label, action)
            } else {
                pending = PendingAction(label, action)
            }
        }
    }

    internal suspend fun submit(candidate: String): TotpChallengeOutcome {
        val outcome = withContext(Dispatchers.IO) { OwnerAuth.unlock(context, dao, candidate) }
        if (outcome.authorized) {
            val next = pending
            pending = null
            next?.let { scope.launch { perform(it.label, it.run) } }
        }
        return outcome
    }

    private suspend fun perform(label: String, action: () -> Unit) {
        withContext(Dispatchers.IO) { runCatching { OwnerAuth.recordEvent(dao, "OWNER_CHANGE", label) } }
        action()
    }
}

@Composable
fun rememberOwnerGate(dao: LockDao): OwnerGateState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(dao) { OwnerGateState(context.applicationContext, dao, scope) }
}

/** Seconds left in the owner session, updated once a second. 0 means locked. */
@Composable
fun rememberOwnerSessionSeconds(): State<Long> {
    val expiresAt by OwnerSession.expiresAtElapsedMs.collectAsState()
    val seconds = remember { mutableLongStateOf(secondsLeft()) }
    LaunchedEffect(expiresAt) {
        do {
            seconds.longValue = secondsLeft()
            delay(1_000L)
        } while (seconds.longValue > 0L)
    }
    return seconds
}

private fun secondsLeft(): Long = (OwnerSession.remainingMs(SystemClock.elapsedRealtime()) + 999L) / 1_000L

@Composable
fun OwnerGateDialog(gate: OwnerGateState) {
    val pending = gate.pending ?: return
    val scope = rememberCoroutineScope()
    var input by remember(pending) { mutableStateOf("") }
    var error by remember(pending) { mutableStateOf<String?>(null) }
    var checking by remember(pending) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { gate.pending = null },
        // The dialog has its own window, so the screen's secure flag does not cover it.
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Owner check") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pending.label, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Quick PIN, 6-digit code or recovery code") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag(OWNER_GATE_INPUT_TAG)
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = input.isNotBlank() && !checking,
                onClick = {
                    checking = true
                    scope.launch {
                        val outcome = gate.submit(input)
                        checking = false
                        if (!outcome.authorized) {
                            input = ""
                            error = outcome.message
                        }
                    }
                }
            ) { Text("Unlock") }
        },
        dismissButton = {
            TextButton(onClick = { gate.pending = null }) { Text("Cancel") }
        }
    )
}

const val OWNER_GATE_INPUT_TAG = "owner_gate_input"
