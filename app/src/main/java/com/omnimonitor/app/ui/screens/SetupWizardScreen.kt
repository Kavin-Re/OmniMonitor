package com.omnimonitor.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import com.omnimonitor.app.feature.lockout.UrlBarGamingWatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SetupWizardStep(
    val id: String,
    val title: String,
    val description: String,
    val granted: Boolean,
    val optional: Boolean = false
)

@Composable
fun SetupWizardScreen(
    steps: List<SetupWizardStep>,
    onGrantStep: (String) -> Unit,
    appExperienceMode: com.omnimonitor.app.core.datastore.AppExperienceMode = com.omnimonitor.app.core.datastore.AppExperienceMode.FULL_MONITOR,
    onSelectAppExperienceMode: (com.omnimonitor.app.core.datastore.AppExperienceMode) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var quickPin by remember { mutableStateOf("") }
    var includeYoutube by remember { mutableStateOf(true) }
    var includeSpotify by remember { mutableStateOf(true) }
    var limitMinutes by remember { mutableIntStateOf(60) }
    var valueSetupStatus by remember { mutableStateOf<String?>(null) }
    var showA11yPrePrompt by remember { mutableStateOf(false) }
    var showFullMonitorPinGate by remember { mutableStateOf(false) }
    var fullMonitorPinInput by remember { mutableStateOf("") }
    var fullMonitorPinError by remember { mutableStateOf<String?>(null) }
    val a11yEnabled = UrlBarGamingWatcher.isServiceEnabled(context)

    if (showFullMonitorPinGate) {
        AlertDialog(
            onDismissRequest = {
                showFullMonitorPinGate = false
                fullMonitorPinInput = ""
                fullMonitorPinError = null
            },
            title = { Text("Enter Quick PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Focus Guard is active. Enter your Quick PIN to switch to Full Device Monitor.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = fullMonitorPinInput,
                        onValueChange = { fullMonitorPinInput = it.filter(Char::isDigit).take(8) },
                        label = { Text("Quick PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (fullMonitorPinError != null) {
                        Text(fullMonitorPinError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val res = ParentCommandEngine.verifyLocalParentPinWithGuard(context, fullMonitorPinInput)
                    if (res.authorized) {
                        showFullMonitorPinGate = false
                        fullMonitorPinInput = ""
                        fullMonitorPinError = null
                        onSelectAppExperienceMode(com.omnimonitor.app.core.datastore.AppExperienceMode.FULL_MONITOR)
                    } else {
                        fullMonitorPinError = res.message
                    }
                }) { Text("Unlock") }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    showFullMonitorPinGate = false
                    fullMonitorPinInput = ""
                    fullMonitorPinError = null
                }) { Text("Cancel") }
            }
        )
    }

    if (showA11yPrePrompt) {
        AlertDialog(
            onDismissRequest = { showA11yPrePrompt = false },
            title = { Text("Enable Browser & App Watcher") },
            text = {
                Text("If Android 13–16 says 'Restricted setting', tap OK and come back — use the 1-tap App Info button below to allow restricted settings.")
            },
            confirmButton = {
                Button(onClick = {
                    showA11yPrePrompt = false
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }) { Text("Open Accessibility") }
            },
            dismissButton = {
                OutlinedButton(onClick = { showA11yPrePrompt = false }) { Text("Cancel") }
            }
        )
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                text = "OmniMonitor Setup Wizard",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            val completed = steps.count { it.granted }
            Text(
                text = "$completed of ${steps.size} capabilities configured",
                style = MaterialTheme.typography.bodySmall
            )
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("1. Value-First Focus Setup (Before Permissions)", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Set your Quick PIN, pick shared apps, and choose a daily limit first.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = quickPin,
                        onValueChange = { quickPin = it.filter(Char::isDigit).take(8) },
                        label = { Text("4–8 Digit Quick PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Include YouTube", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = includeYoutube, onCheckedChange = { includeYoutube = it })
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Include Spotify", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = includeSpotify, onCheckedChange = { includeSpotify = it })
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(30, 60, 90).forEach { mins ->
                            if (limitMinutes == mins) {
                                Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("${mins}m") }
                            } else {
                                OutlinedButton(onClick = { limitMinutes = mins }, modifier = Modifier.weight(1f)) { Text("${mins}m") }
                            }
                        }
                    }
                    Button(
                        onClick = {
                            if (quickPin.length < 4 && !ParentCommandEngine.hasLocalParentPin(context)) {
                                valueSetupStatus = "Enter at least 4 digits for Quick PIN."
                                return@Button
                            }
                            scope.launch {
                                if (quickPin.length >= 4) {
                                    ParentCommandEngine.setLocalParentPin(context, quickPin)
                                }
                                withContext(Dispatchers.IO) {
                                    GameLockoutCoordinator.activateSharedDeviceDefaults(context, includeSpotify, includeYoutube)
                                    val dao = com.omnimonitor.app.core.database.AppDatabase.getInstance(context).lockDao()
                                    val existing = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
                                    if (existing != null) {
                                        dao.upsertRule(existing.copy(dailyBudgetMs = limitMinutes * 60_000L, updatedAtUtc = System.currentTimeMillis()))
                                    }
                                }
                                valueSetupStatus = "Saved Quick PIN, apps & ${limitMinutes}m limit."
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Save Focus Setup") }
                    if (valueSetupStatus != null) {
                        Text(valueSetupStatus!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        if (!a11yEnabled) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("2. Browser YouTube & App Watcher (Restricted Settings Rescue)", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Android 13–16 guide: 1. Open App Info → 2. Tap ⋮ (top-right) → 3. Tap Allow restricted settings.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.parse("package:${context.packageName}")
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Open App Info") }
                            Button(
                                onClick = { showA11yPrePrompt = true },
                                modifier = Modifier.weight(1f)
                            ) { Text("Enable Watcher") }
                        }
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose Your App Mode", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Focus & Shared Mode opens directly to Focus Guard with a 3-tab bar. Full Monitor shows all device telemetry.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        com.omnimonitor.app.core.datastore.AppExperienceMode.entries.forEach { mode ->
                            val selected = appExperienceMode == mode
                            val label = if (mode == com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST) "Focus & Shared" else "Full Monitor"
                            if (selected) {
                                Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(label) }
                            } else {
                                androidx.compose.material3.OutlinedButton(
                                    onClick = {
                                        if (appExperienceMode == com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST &&
                                            mode == com.omnimonitor.app.core.datastore.AppExperienceMode.FULL_MONITOR &&
                                            ParentCommandEngine.hasLocalParentPin(context)
                                        ) {
                                            showFullMonitorPinGate = true
                                        } else {
                                            onSelectAppExperienceMode(mode)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text(label) }
                            }
                        }
                    }
                }
            }
        }
        items(steps, key = { it.id }) { step ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = step.title + if (step.optional) " (Optional)" else "",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(step.description, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        onClick = { onGrantStep(step.id) },
                        enabled = !step.granted
                    ) {
                        Text(if (step.granted) "Granted" else "Configure")
                    }
                }
            }
        }
    }
}
