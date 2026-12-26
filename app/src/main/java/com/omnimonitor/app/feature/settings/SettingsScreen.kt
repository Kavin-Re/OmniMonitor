package com.omnimonitor.app.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.omnimonitor.app.core.resilience.EncryptedBackupEngine
import com.omnimonitor.app.core.resilience.SelfCrashGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.datastore.AppExperienceMode
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.datastore.OmniThemeMode
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.core.monitoring.FailureDetection
import com.omnimonitor.app.core.shizuku.ShizukuBridge
import com.omnimonitor.app.core.shizuku.ShizukuStatus
import com.omnimonitor.app.core.web.WebCompanionState
import com.omnimonitor.app.ui.components.KeyValueRow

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
                            val res = com.omnimonitor.app.feature.lockout.ParentCommandEngine.verifyLocalParentPinWithGuard(context, modePinInput)
                            if (res.authorized) {
                                showPinGateForFullMonitor = false
                                modePinInput = ""
                                modePinError = null
                                onSelectAppExperienceMode(AppExperienceMode.FULL_MONITOR)
                            } else {
                                modePinError = res.message
                            }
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
                        text = "Choose Focus & Shared Mode to launch straight into Focus Guard with a 3-tab shell, or Full Device Monitor for all telemetry.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AppExperienceMode.entries.forEach { mode ->
                            val selected = settings.appExperienceMode == mode
                            val label = if (mode == AppExperienceMode.FOCUS_FIRST) "Focus & Shared" else "Full Monitor"
                            if (selected) {
                                Button(onClick = {}, modifier = Modifier.weight(1f)) {
                                    Text(label)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        val isProtected = com.omnimonitor.app.feature.lockout.ParentCommandEngine.hasLocalParentPin(context)
                                        if (settings.appExperienceMode == AppExperienceMode.FOCUS_FIRST &&
                                            mode == AppExperienceMode.FULL_MONITOR &&
                                            isProtected
                                        ) {
                                            showPinGateForFullMonitor = true
                                        } else {
                                            onSelectAppExperienceMode(mode)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(label)
                                }
                            }
                        }
                    }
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
                    var relayEnabled by remember { mutableStateOf(com.omnimonitor.app.feature.lockout.RemoteRelayClient.isEnabled(context)) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Encrypted Remote Relay (ntfy.sh)", style = MaterialTheme.typography.bodyMedium)
                            Text("Optional E2E-encrypted cross-city sync (off by default)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = relayEnabled,
                            onCheckedChange = { on ->
                                relayEnabled = on
                                com.omnimonitor.app.feature.lockout.RemoteRelayClient.setEnabled(context, on)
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

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Encrypted Chunked AEAD Backup", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = backupPassphrase,
                        onValueChange = { backupPassphrase = it },
                        label = { Text("Backup Passphrase") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (backupPassphrase.length < 6) {
                                backupStatus = "Use at least 6 characters."
                                return@Button
                            }
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        com.omnimonitor.app.core.database.AppDatabase.getInstance(context)
                                            .openHelper.writableDatabase
                                            .query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                                        val dbFile = context.getDatabasePath("omnimonitor.db")
                                        val outFile = File(context.filesDir, "omnimonitor_backup.ombk")
                                        dbFile.inputStream().use { ins ->
                                            outFile.outputStream().use { out ->
                                                EncryptedBackupEngine.encryptChunked(ins, out, backupPassphrase.toCharArray())
                                            }
                                        }
                                        "Encrypted backup saved (${outFile.length() / 1024} KB)"
                                    }.getOrElse { "Backup failed: ${it.message}" }
                                }
                                backupStatus = res
                            }
                        }) { Text("Create Encrypted Backup") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val inFile = File(context.filesDir, "omnimonitor_backup.ombk")
                                        if (!inFile.exists()) return@runCatching "No backup file found."
                                        val valid = inFile.inputStream().use { ins ->
                                            EncryptedBackupEngine.verifyChunked(ins, backupPassphrase.toCharArray())
                                        }
                                        if (valid) {
                                            "Verified backup (valid AES-GCM chunks & SQLite3 header)"
                                        } else {
                                            "Backup verification failed (wrong passphrase or corrupt header)."
                                        }
                                    }.getOrElse { "Verify failed: ${it.message}" }
                                }
                                backupStatus = res
                            }
                        }) { Text("Verify Backup") }
                    }
                    val safRestoreLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                        contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
                    ) { uri ->
                        if (uri != null) {
                            if (backupPassphrase.length < 6) {
                                backupStatus = "Enter backup passphrase (6+ chars) before restoring."
                                return@rememberLauncherForActivityResult
                            }
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val verified = context.contentResolver.openInputStream(uri)?.use { ins ->
                                            EncryptedBackupEngine.verifyChunked(ins, backupPassphrase.toCharArray())
                                        } ?: false
                                        if (!verified) return@runCatching "Restore aborted: invalid passphrase or corrupt backup."
                                        val dbFile = context.getDatabasePath("omnimonitor.db")
                                        val tmpFile = File(dbFile.parentFile, "omnimonitor.db.restore.tmp")
                                        context.contentResolver.openInputStream(uri)?.use { ins ->
                                            tmpFile.outputStream().use { out ->
                                                EncryptedBackupEngine.decryptChunked(ins, out, backupPassphrase.toCharArray())
                                            }
                                        } ?: return@runCatching "Unable to open selected backup."
                                        val headerBytes = tmpFile.inputStream().use { ins ->
                                            ByteArray(16).also { buf -> ins.read(buf) }
                                        }
                                        if (!EncryptedBackupEngine.hasValidSqliteHeader(headerBytes)) {
                                            tmpFile.delete()
                                            return@runCatching "Restore aborted: decrypted file is not a valid SQLite DB."
                                        }
                                        val checkOk = runCatching {
                                            android.database.sqlite.SQLiteDatabase.openDatabase(
                                                tmpFile.absolutePath,
                                                null,
                                                android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                                            ).use { sq ->
                                                sq.rawQuery("PRAGMA integrity_check", null).use { c ->
                                                    c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
                                                }
                                            }
                                        }.getOrDefault(false)
                                        if (!checkOk) {
                                            tmpFile.delete()
                                            return@runCatching "Restore aborted: SQLite integrity_check failed."
                                        }
                                        val db = com.omnimonitor.app.core.database.AppDatabase.getInstance(context)
                                        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                                        db.close()
                                        File(dbFile.parentFile, "omnimonitor.db-wal").delete()
                                        File(dbFile.parentFile, "omnimonitor.db-shm").delete()
                                        if (tmpFile.renameTo(dbFile)) {
                                            "Atomic SAF restore succeeded — restart app to reload DB."
                                        } else {
                                            tmpFile.delete()
                                            "Restore failed during atomic swap."
                                        }
                                    }.getOrElse { "Restore failed: ${it.message}" }
                                }
                                backupStatus = res
                            }
                        }
                    }
                    OutlinedButton(onClick = { safRestoreLauncher.launch(arrayOf("*/*")) }) {
                        Text("Restore from SAF Backup")
                    }
                    backupStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                }
            }
        }
    }
}
