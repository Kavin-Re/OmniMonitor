package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val PARENT_DOOR_LABEL = "Parent? Unlock Console"
internal const val PARENT_DOOR_INPUT_TAG = "parent_door_input"

/**
 * What a shared phone shows before a parent unlocks: the time left, where it went, and the way in for the parent. No tab,
 * setting or warning of the console, because those are not for the child and would only tell what does not work.
 */
@Composable
fun ChildHomeScreen(openUsage: Boolean = false, navigationRequest: Int = 0, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var usageOpen by rememberSaveable(navigationRequest) { mutableStateOf(openUsage) }
    var doorOpen by remember { mutableStateOf(false) }
    var changes by remember { mutableIntStateOf(0) }
    val today = rememberTimeToday(changes)
    val usage = rememberUsedToday(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, today?.usedMs)

    if (doorOpen) {
        ParentDoorDialog(
            onDismiss = { doorOpen = false },
            onParentMode = {
                doorOpen = false
                changes++
            }
        )
    }
    if (usageOpen) {
        UsageTimeScreen(onBack = { usageOpen = false }, modifier = modifier)
        return
    }
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "Time Left Today", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() }
            )
            TimeHero(today, forChild = true) {
                if (today?.status is GuardStatus.ParentMode) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { ParentModeManager.endNow(context) }
                                changes++
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("End Parent Mode") }
                }
            }
            UsageTimeCard(usage) {
                OutlinedButton(onClick = { usageOpen = true }, modifier = Modifier.fillMaxWidth()) { Text(SEE_WHEN_AND_WHERE) }
            }
        }
        OutlinedButton(onClick = { doorOpen = true }, modifier = Modifier.fillMaxWidth()) { Text(PARENT_DOOR_LABEL) }
    }
}

/** One code, two ways on: the settings, or only the limits paused for a moment. */
@Composable
private fun ParentDoorDialog(onDismiss: () -> Unit, onParentMode: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val offersParentMode = remember { ParentModeManager.isOffered(context) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }

    fun submit(check: suspend (String) -> TotpChallengeOutcome, onRight: () -> Unit) {
        if (checking) return
        checking = true
        scope.launch {
            val entered = code
            val outcome = withContext(Dispatchers.IO) { check(entered) }
            checking = false
            code = ""
            if (outcome.authorized) onRight() else error = outcome.message
        }
    }
    // The open session itself brings the console.
    fun openConsole() = submit({ OwnerAuth.unlock(context, AppDatabase.getInstance(context).lockDao(), it) }, onDismiss)

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("For Parents") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OwnerCodeField(code, { code = it }, PARENT_DOOR_INPUT_TAG, onDone = ::openConsole)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Button(
                    enabled = code.isNotBlank() && !checking, onClick = ::openConsole, modifier = Modifier.fillMaxWidth()
                ) { Text("Open Console") }
                Note("Add time, pause games or change the limits.")
                if (offersParentMode) {
                    OutlinedButton(
                        enabled = code.isNotBlank() && !checking,
                        onClick = {
                            submit({ ParentModeManager.unlock(context, it) }) {
                                confirmParentMode(context)
                                onParentMode()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(PARENT_MODE_START_LABEL) }
                    Note("Use the phone yourself without limits. ${ParentModeManager.HOW_IT_ENDS}")
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun Note(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
