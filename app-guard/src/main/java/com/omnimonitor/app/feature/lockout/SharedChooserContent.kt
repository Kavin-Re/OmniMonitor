package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Checks the code, and when it is right opens the apps of the rule for 15 minutes. */
internal suspend fun unlockFor15Minutes(context: Context, ruleId: String, code: String, source: String): TotpChallengeOutcome {
    val nowUtc = TrustedTimeClock.now().trustedUtcMs
    val outcome = TotpVerificationService.verifyWithPinOrTotp(
        context, AppDatabase.getInstance(context).lockDao(), code, nowUtc, SystemClock.elapsedRealtime()
    )
    if (outcome.authorized) {
        // A study sprint outranks a pass, so without this the right code would open nothing.
        GameLockoutCoordinator.stopStudySprint(context)
        GrantsLedger.startPass(context, TimedPassAndFriction.createTimedPass(ruleId, 15, nowUtc, source))
        GameLockoutCoordinator.releaseAllLocks(context)
        GameLockoutCoordinator.tickEnforcement(context)
    }
    return outcome
}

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
    onScanPass: () -> Unit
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
                OutlinedButton(onClick = onScanPass, modifier = Modifier.weight(1f)) { Text("Scan Pass QR") }
            }
        }
        OutlinedButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
        if (offersParentMode) ParentModeEntry(onStarted = onDone)
        MoreParentOptions(pkgName, ruleId, isResting, onDone)
    }
}

/** The narrower choices: only this app, or 15 minutes for the child. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MoreParentOptions(pkgName: String, ruleId: String, isResting: Boolean, onDone: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var duration by rememberSaveable { mutableStateOf(AdultSessionDuration.UNTIL_CLOSE) }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }

    TextButton(onClick = { open = !open }, modifier = Modifier.fillMaxWidth()) {
        Text(if (open) "Fewer Parent Options" else "More Parent Options")
    }
    if (!open) return

    fun submit(action: suspend (String) -> TotpChallengeOutcome) {
        checking = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { action(code) }
            checking = false
            code = ""
            if (outcome.authorized) onDone() else error = outcome.message
        }
    }
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.take(20) },
        label = { Text("PIN, code or recovery code") },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (isResting) {
        OutlinedButton(
            enabled = code.isNotBlank() && !checking,
            onClick = {
                submit { entered ->
                    unlockFor15Minutes(context, ruleId, entered, "chooser_unlock").also {
                        if (it.authorized) SharedAppSessionManager.startChildCountedSession(pkgName)
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Unlock 15m for the Child") }
    }
    Text("Only this app, not counted:", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AdultSessionDuration.entries.forEach { choice ->
            FilterChip(selected = duration == choice, onClick = { duration = choice }, label = { Text(choice.label) })
        }
    }
    Text(
        "It also ends when the screen turns off.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Button(
        enabled = code.isNotBlank() && !checking,
        onClick = {
            val chosen = duration
            submit { entered ->
                TotpVerificationService.verifyWithPinOrTotp(
                    context, AppDatabase.getInstance(context).lockDao(), entered,
                    TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                ).also {
                    if (it.authorized) {
                        SharedAppSessionManager.startAdultSession(context, pkgName, chosen)
                        GameLockoutCoordinator.releaseAllLocks(context)
                    }
                }
            }
        },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Start Adult Session") }
}
