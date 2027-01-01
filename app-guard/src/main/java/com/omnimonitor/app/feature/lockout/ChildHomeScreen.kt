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
        ParentDoorDialog(onDismiss = { doorOpen = false })
    }
    if (usageOpen) {
        UsageTimeScreen(onBack = { usageOpen = false }, modifier = modifier, showIcons = false)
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
            UsageTimeCard(usage, showIcons = false) {
                OutlinedButton(onClick = { usageOpen = true }, modifier = Modifier.fillMaxWidth()) { Text(SEE_WHEN_AND_WHERE) }
            }
        }
        ParentLink({ doorOpen = true }, Modifier.fillMaxWidth())
    }
}

/** Only the PIN. What a parent can do comes after it, in the console. */
@Composable
private fun ParentDoorDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }

    // The open session itself brings the console.
    fun openConsole() {
        if (checking || code.isBlank()) return
        checking = true
        scope.launch {
            val entered = code
            val outcome = withContext(Dispatchers.IO) { OwnerAuth.unlock(context, AppDatabase.getInstance(context).lockDao(), entered) }
            checking = false
            code = ""
            if (outcome.authorized) onDismiss() else error = outcome.message
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(PARENT_DOOR_TITLE) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OwnerCodeField(code, { code = it }, PARENT_DOOR_INPUT_TAG, onDone = ::openConsole)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { Button(enabled = code.isNotBlank() && !checking, onClick = ::openConsole) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
