package com.omnimonitor.app.feature.settings

import com.omnimonitor.app.ui.components.AlertsOffNotice
import com.omnimonitor.app.ui.components.rememberAlertsAccess
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.datastore.AppExperienceMode
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.datastore.OmniThemeMode
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.core.export.TelemetryExporter
import com.omnimonitor.app.core.history.HistoryExporter
import com.omnimonitor.app.core.history.HistoryKeeper
import com.omnimonitor.app.core.monitoring.FailureDetection
import com.omnimonitor.app.core.monitoring.FloatingHudService
import com.omnimonitor.app.core.monitoring.LiveMonitorService
import com.omnimonitor.app.core.monitoring.TelemetryHub
import com.omnimonitor.app.core.resilience.ProcessRestarter
import com.omnimonitor.app.core.resilience.SelfCrashGuard
import com.omnimonitor.app.core.shizuku.ShizukuBridge
import com.omnimonitor.app.core.shizuku.ShizukuStatus
import com.omnimonitor.app.core.web.WebCompanionState
import com.omnimonitor.app.core.update.AppUpdateWorker
import com.omnimonitor.app.core.update.AppUpdater
import com.omnimonitor.app.ui.components.KeyValueRow
import com.omnimonitor.app.ui.components.ReleaseUpdateCard
import com.omnimonitor.app.ui.components.rememberDocumentSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    diagnostics: List<ApiDiagnosticItem>,
    failures: List<FailureDetection> = emptyList(),
    coverage: List<CoverageLedgerEntity> = emptyList(),
    bootSessions: List<BootSessionEntity> = emptyList(),
    settings: DataPlanSettings,
    shizuku: ShizukuStatus = ShizukuStatus(),
    webCompanion: WebCompanionState = WebCompanionState(),
    onToggleNotificationTitles: (Boolean) -> Unit,
    onToggleWebCompanion: (Boolean) -> Unit = {},
    onSelectThemeMode: (OmniThemeMode) -> Unit = {},
    onToggleDynamicColor: (Boolean) -> Unit = {},
    onSelectAppExperienceMode: (AppExperienceMode) -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var backupPassphrase by remember { mutableStateOf("") }
    var backupStatus by remember { mutableStateOf<String?>(null) }
    val isFocusFirst = settings.appExperienceMode == AppExperienceMode.FOCUS_FIRST
    val alerts = rememberAlertsAccess()
    var showTechnicalDiagnostics by remember(isFocusFirst) { mutableStateOf(!isFocusFirst) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (SelfCrashGuard.safeModeActive) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Safe Mode Active (Crash Guard)", fontWeight = FontWeight.Bold)
                        Text("3+ rapid crashes were detected. Non-essential background collectors are paused.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = {
                            SelfCrashGuard.clearCrashHistory(context)
                            backupStatus = "Crash history cleared."
                        }) { Text("Exit Safe Mode") }
                    }
                }
            }
        }
        item {
            ReleaseUpdateCard(updater = AppUpdater, schedule = AppUpdateWorker, onMessage = { backupStatus = it })
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Appearance",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Charcoal Dark (#0F1114) is the default instrument panel. AMOLED uses pure #000000 with softened #E6E8EB ink.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OmniThemeMode.entries.forEach { mode ->
                            androidx.compose.material3.FilterChip(
                                selected = settings.themeMode == mode,
                                onClick = { onSelectThemeMode(mode) },
                                label = { Text(mode.label, maxLines = 1) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Dynamic Color (Material You)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                                    "Use wallpaper accent palette" else "Requires Android 12+",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.useDynamicColor,
                            onCheckedChange = onToggleDynamicColor,
                            enabled = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                        )
                    }
                }
            }
        }
        item {
            var showPinGateForFullMonitor by remember { mutableStateOf(false) }
            var modePinInput by remember { mutableStateOf("") }
            var modePinError by remember { mutableStateOf<String?>(null) }

            if (showPinGateForFullMonitor) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = {
                        showPinGateForFullMonitor = false
                        modePinInput = ""
                        modePinError = null
                    },
                    title = { Text("Enter Quick PIN") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Focus Guard is active. Enter your Quick PIN to switch back to Full Device Monitor.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedTextField(
                                value = modePinInput,
                                onValueChange = { modePinInput = it.filter(Char::isDigit).take(8) },
                                label = { Text("Quick PIN") },
                                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (modePinError != null) {
                                Text(modePinError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            val expectedToken = com.omnimonitor.app.core.automation.AutomationReceiver.getToken(context)
                            val ok = if (!expectedToken.isNullOrBlank()) {
                                com.omnimonitor.app.core.automation.AutomationReceiver.verifyToken(expectedToken, modePinInput.trim())
                            } else {
                                modePinInput.trim().length >= 4
                            }
                            if (!ok) {
                                modePinError = if (!expectedToken.isNullOrBlank()) "Enter your configured Automation token to unlock." else "Enter at least 4 characters."
                                return@Button
                            }
                            showPinGateForFullMonitor = false
                            modePinInput = ""
                            modePinError = null
                            onSelectAppExperienceMode(AppExperienceMode.FULL_MONITOR)
                        }) { Text("Unlock") }
                    },
                    dismissButton = {
                        OutlinedButton(onClick = {
                            showPinGateForFullMonitor = false
                            modePinInput = ""
                            modePinError = null
                        }) { Text("Cancel") }
                    }
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "App Mode",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Full Device Monitor is active in this app. For Focus Guard & Shared Phone Mode, use the dedicated OmniGuard app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        item {
            var appLock by remember { mutableStateOf(com.omnimonitor.app.core.security.AppLockGuard.appLockEnabled) }
            var flagSecure by remember { mutableStateOf(com.omnimonitor.app.core.security.AppLockGuard.flagSecureEnabled) }
            val hostActivity = context as? android.app.Activity
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "App Lock & Screen Privacy",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Biometric / Device PIN Lock", style = MaterialTheme.typography.bodyMedium)
                            Text("Require unlock when opening OmniMonitor", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = appLock,
                            onCheckedChange = { on ->
                                appLock = on
                                com.omnimonitor.app.core.security.AppLockGuard.setAppLockEnabled(context, on)
                            }
                        )
                    }
                    if (appLock) {
                        Text(
                            text = "Shared-Phone note: Android BiometricPrompt accepts any fingerprint or device PIN enrolled on this phone. Use Quick PIN or Primary Phone TOTP for shared-device limits.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Block Screenshots (FLAG_SECURE)", style = MaterialTheme.typography.bodyMedium)
                            Text("Hide OmniMonitor from screenshots & recents preview", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = flagSecure,
                            onCheckedChange = { on ->
                                flagSecure = on
                                com.omnimonitor.app.core.security.AppLockGuard.setFlagSecureEnabled(context, hostActivity, on)
                            }
                        )
                    }
                    var autoEnabled by remember { mutableStateOf(com.omnimonitor.app.core.automation.AutomationReceiver.isEnabled(context)) }
                    var autoToken by remember { mutableStateOf(com.omnimonitor.app.core.automation.AutomationReceiver.getToken(context)) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Automation Broadcast Contract", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (autoEnabled && autoToken != null) "Token (48-char): ${autoToken!!}"
                                else "Disabled by default (requires extra_token)",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (autoEnabled && autoToken != null) {
                                OutlinedButton(onClick = {
                                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(autoToken!!))
                                }) { Text("Copy Automation Token") }
                            }
                        }
                        Switch(
                            checked = autoEnabled,
                            onCheckedChange = { on ->
                                autoEnabled = on
                                autoToken = com.omnimonitor.app.core.automation.AutomationReceiver.setEnabled(context, on)
                            }
                        )
                    }
                }
            }
        }
        item {
            var enabledRecipes by remember {
                mutableStateOf(com.omnimonitor.app.core.rules.AutomationRulesEngine.getEnabledRecipeIds(context))
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "1-Tap Automation Recipes",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (enabledRecipes.isNotEmpty()) AlertsOffNotice(alerts)
                    com.omnimonitor.app.core.rules.AutomationRulesEngine.builtInRecipes.forEach { recipe ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(recipe.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(recipe.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = recipe.id in enabledRecipes,
                                onCheckedChange = { on ->
                                    enabledRecipes = com.omnimonitor.app.core.rules.AutomationRulesEngine.setRecipeEnabled(context, recipe.id, on)
                                    if (on) alerts.askIfNeeded()
                                }
                            )
                        }
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Notification Privacy Tiers",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Package name, timestamp, and category are stored by default. Notification bodies are never stored.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Store notification titles (opt-in)")
                        Switch(
                            checked = settings.storeNotificationTitles,
                            onCheckedChange = onToggleNotificationTitles
                        )
                    }
                    KeyValueRow("Retention", "${settings.notificationRetentionDays} days")
                }
            }
        }

        if (isFocusFirst) {
            item {
                OutlinedButton(
                    onClick = { showTechnicalDiagnostics = !showTechnicalDiagnostics },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (showTechnicalDiagnostics) "Technical & Diagnostics ▴"
                        else "Technical & Diagnostics ▾"
                    )
                }
            }
        }

        if (showTechnicalDiagnostics) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Extended Diagnostics (Shizuku)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    KeyValueRow(
                        "Status",
                        when {
                            shizuku.hasPermission -> "Authorized"
                            shizuku.isBinderAlive -> "Running (Needs Permission)"
                            shizuku.isInstalled -> "Installed (Stopped)"
                            else -> "Not Installed"
                        }
                    )
                    if (shizuku.isBinderAlive && !shizuku.hasPermission) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(onClick = { ShizukuBridge.requestPermission() }) {
                            Text("Grant Shizuku Access")
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Web Companion & Automation Contract",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    KeyValueRow(
                        "Companion Server",
                        if (webCompanion.isRunning) "${webCompanion.bindHost}:${webCompanion.port}" else "Stopped"
                    )
                    if (webCompanion.isRunning) {
                        var revealToken by remember { mutableStateOf(false) }
                        Text(
                            text = if (revealToken) {
                                "Bearer (64-char): ${webCompanion.ephemeralToken}"
                            } else {
                                "Bearer (64-char): ${webCompanion.ephemeralToken.take(8)}••••${webCompanion.ephemeralToken.takeLast(4)}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { revealToken = !revealToken }) {
                                Text(if (revealToken) "Hide Token" else "Reveal Token")
                            }
                            OutlinedButton(onClick = {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(webCompanion.ephemeralToken))
                            }) { Text("Copy Token") }
                            OutlinedButton(onClick = {
                                clipboard.setText(
                                    androidx.compose.ui.text.AnnotatedString(
                                        "adb forward tcp:${webCompanion.port} tcp:${webCompanion.port}"
                                    )
                                )
                            }) { Text("Copy adb forward") }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onToggleWebCompanion(false) }) {
                            Text(if (webCompanion.isRunning) "Stop Web Companion" else "Start Localhost (127.0.0.1)")
                        }
                        if (!webCompanion.isRunning) {
                            OutlinedButton(onClick = { onToggleWebCompanion(true) }) {
                                Text("Start Tailscale")
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Automation: com.omnimonitor.app.ACTION_GET_SNAPSHOT / ACTION_TOGGLE_LIVE_MONITOR",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(onClick = {
                        com.omnimonitor.app.core.resilience.OemCompatibilityRegistry.openOemAutostartOrBatterySettings(context)
                    }) {
                        Text("Open OEM Battery / Autostart Settings")
                    }
                }
            }
        }

        item {
            Text(
                text = "API Diagnostics (Live Device Capabilities)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }

        items(diagnostics) { item ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val actionIntent = when {
                        item.name.contains("Usage", ignoreCase = true) ->
                            android.content.Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)
                        item.name.contains("Notification", ignoreCase = true) ->
                            android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        item.name.contains("Overlay", ignoreCase = true) ->
                            android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:${context.packageName}")
                            )
                        item.name.contains("Accessibility", ignoreCase = true) ->
                            android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        else ->
                            android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:${context.packageName}")
                            )
                    }.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(actionIntent) }
                }
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(
                        item.name,
                        when (item.state) {
                            CapabilityState.AVAILABLE -> "AVAILABLE"
                            CapabilityState.NEEDS_ACCESS -> "NEEDS ACCESS"
                            CapabilityState.RESTRICTED -> "RESTRICTED"
                            CapabilityState.UNAVAILABLE -> "UNAVAILABLE"
                        }
                    )
                    Text(
                        text = "${item.category} • ${item.detail}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (failures.isNotEmpty()) {
            item {
                Text(
                    text = "Failure Detectors (${failures.size} active)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(failures) { f ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow(f.code.name, if (f.recoverable) "Recoverable" else "Critical")
                        Text(f.message, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (coverage.isNotEmpty()) {
            item {
                Text(
                    text = "Coverage Ledger (${coverage.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(coverage.take(10)) { c ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow(c.collectorName, c.status)
                        Text(c.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (bootSessions.isNotEmpty()) {
            item {
                Text(
                    text = "Boot Sessions (${bootSessions.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            items(bootSessions.take(5)) { b ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        KeyValueRow("Boot #${b.bootCount}", b.bootId.take(12))
                    }
                }
            }
        }
        }

        item { HistoryCard() }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Encrypted Backup", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = backupPassphrase,
                        onValueChange = { backupPassphrase = it },
                        label = { Text("Backup Passphrase") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val saver = rememberDocumentSaver { backupStatus = it }
                    var chosenAction by remember { mutableStateOf(BackupAction.VERIFY) }
                    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) {
                            backupStatus = "Working…"
                            scope.launch { backupStatus = useBackup(context, uri, backupPassphrase.toCharArray(), chosenAction) }
                        }
                    }
                    fun withPassphrase(action: () -> Unit) {
                        if (backupPassphrase.length < 6) backupStatus = "Use at least 6 characters for the passphrase." else action()
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            withPassphrase {
                                val passphrase = backupPassphrase.toCharArray()
                                saver.save(TelemetryExporter.fileName("backup", "ombk"), "application/octet-stream") {
                                    AppDatabase.backup(context).export(it, passphrase)
                                }
                            }
                        }) { Text("Create Backup") }
                        OutlinedButton(onClick = {
                            withPassphrase {
                                chosenAction = BackupAction.VERIFY
                                openBackup.launch(arrayOf("*/*"))
                            }
                        }) { Text("Check a Backup") }
                        OutlinedButton(onClick = {
                            withPassphrase {
                                chosenAction = BackupAction.RESTORE
                                openBackup.launch(arrayOf("*/*"))
                            }
                        }) { Text("Restore") }
                    }
                    Text(
                        "Restoring replaces all history on this phone and restarts the app.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    backupStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                }
            }
        }
    }
}

private enum class BackupAction { VERIFY, RESTORE }

private suspend fun useBackup(context: Context, uri: Uri, passphrase: CharArray, action: BackupAction): String =
    withContext(Dispatchers.IO) {
        fun open() = checkNotNull(context.contentResolver.openInputStream(uri)) { "The file could not be opened." }
        val backup = AppDatabase.backup(context)
        try {
            open().use { backup.verify(it, passphrase) }
            if (action == BackupAction.VERIFY) return@withContext "This backup is complete and the passphrase is right."
            // Nothing may touch the database between closing it and the restart.
            context.stopService(Intent(context, LiveMonitorService::class.java))
            context.stopService(Intent(context, FloatingHudService::class.java))
            TelemetryHub.get(context).shutDown()
            try {
                open().use { backup.restore(it, passphrase) }
            } finally {
                // Also after a failure, because the measuring has already been stopped.
                ProcessRestarter.restart(context)
            }
            "Restored. Restarting."
        } catch (e: Exception) {
            e.message ?: "The backup could not be read."
        }
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryCard() {
    val context = LocalContext.current
    var status by remember { mutableStateOf<String?>(null) }
    var days by remember { mutableStateOf(HistoryKeeper.eventDays(context)) }
    val size = remember { FormatUtils.formatBytes(HistoryKeeper.databaseBytes(context)) }
    val saver = rememberDocumentSaver { status = it }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("History", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            KeyValueRow("Size on this phone", size)
            Text(
                "Battery and network samples are kept in detail for ${HistoryKeeper.RAW_DAYS} days, then as hourly and later daily figures. " +
                    "Events are removed after:",
                style = MaterialTheme.typography.bodySmall
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HistoryKeeper.EVENT_DAY_CHOICES.forEach { choice ->
                    FilterChip(
                        selected = days == choice,
                        onClick = {
                            HistoryKeeper.setEventDays(context, choice)
                            days = choice
                        },
                        label = { Text("$choice days") }
                    )
                }
            }
            OutlinedButton(onClick = {
                saver.save(TelemetryExporter.fileName("history", "zip"), "application/zip") {
                    HistoryExporter.writeZip(AppDatabase.getInstance(context), it)
                }
            }) { Text("Export All History") }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        }
    }
}
