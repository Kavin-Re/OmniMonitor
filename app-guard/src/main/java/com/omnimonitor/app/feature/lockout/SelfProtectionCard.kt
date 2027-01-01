package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.ui.components.SwitchRow
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontFamily
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SelfProtectionState(
    val enabled: Boolean = false,
    val adminActive: Boolean = false,
    val watcherOn: Boolean = false,
    val deviceOwner: Boolean = false,
    val hardened: Boolean = false,
    val canRestoreWatcher: Boolean = false,
    val hasCredential: Boolean = false,
    val stuckAsChild: Boolean = false,
    val debuggingBlocked: Boolean = false,
    val watcherForbidden: Boolean = false
) {
    val summary: Pair<String, StatusTone>
        get() = when {
            !enabled -> "Off" to StatusTone.WARNING
            hardened -> "Cannot be uninstalled" to StatusTone.GOOD
            adminActive && watcherOn -> "On" to StatusTone.GOOD
            else -> "Not finished" to StatusTone.CRITICAL
        }

    companion object {
        suspend fun read(context: Context, dao: LockDao) = SelfProtectionState(
            enabled = SelfProtection.isEnabled(context),
            adminActive = SelfProtection.isAdminActive(context),
            watcherOn = UrlBarGamingWatcher.isWorking(context),
            deviceOwner = DeviceOwnerEnforcer.isDeviceOwner(context),
            hardened = DeviceOwnerEnforcer.isHardened(context),
            watcherForbidden = AdvancedProtection.blocksWatcher(context),
            debuggingBlocked = DeviceOwnerEnforcer.isDebuggingBlocked(context),
            canRestoreWatcher = AccessibilityKeeper.canRestore(context),
            hasCredential = OwnerAuth.isCredentialConfigured(context, dao),
            // This flavor has no Family tab, so a phone that a command made a child's could not go back.
            stuckAsChild = BuildConfig.SHARED_PHONE_ONLY && ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED
        )
    }
}

/** Turns the protection of OmniGuard itself on and off, and leads through its steps with and without a computer. */
@Composable
fun SelfProtectionCard(
    gate: OwnerGateState,
    dao: LockDao,
    refreshKey: Any?,
    onMessage: (String) -> Unit,
    onChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(SelfProtectionState()) }
    var changes by remember { mutableIntStateOf(0) }
    var confirmRemoval by remember { mutableStateOf(false) }
    var showComputerSetup by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(refreshKey, changes) { state = withContext(Dispatchers.IO) { SelfProtectionState.read(context, dao) } }

    fun changed(message: String) {
        changes++
        onMessage(message)
        onChanged()
    }

    val adminRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        OwnerSession.onPickerResult()
        changed(
            if (SelfProtection.isAdminActive(context)) "Device admin is on."
            else "Device admin is still off. If Android said \"Restricted setting\", use \"Allow restricted settings\" below."
        )
    }

    fun copy(label: String, command: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, command))
        onMessage("Copied.")
    }

    GroupedSection(title = "Protect OmniGuard itself") {
        val (summary, tone) = state.summary
        StatusPill(text = summary, tone = tone)
        SwitchRow(checked = state.enabled, onCheckedChange = { on ->
            gate.require(if (on) "Protect OmniGuard from being removed" else "Stop protecting OmniGuard") {
                scope.launch {
                    changed(withContext(Dispatchers.IO) { switchProtection(context, dao, on) })
                }
            }
        }) {
            Text("Ask for the PIN before OmniGuard can be uninstalled, stopped or turned off")
        }
        if (!state.hasCredential) {
            Text("Set a Quick PIN or an authenticator first.", style = MaterialTheme.typography.bodySmall)
        }
        if (state.enabled && !state.adminActive) {
            Text(
                "Device admin is off, so OmniGuard can be uninstalled.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
            )
            Button(
                onClick = {
                    OwnerSession.keepThroughPicker()
                    runCatching { adminRequest.launch(SelfProtection.requestAdminIntent(context)) }
                        .onFailure { OwnerSession.onPickerResult() }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Turn on device admin") }
        }
        if (state.enabled && !state.watcherOn && state.watcherForbidden) {
            Text(AdvancedProtection.WHY_WATCHER_IS_OFF, style = MaterialTheme.typography.bodySmall)
        } else if (state.enabled && !state.watcherOn) {
            Text(
                "The accessibility service is off, so its settings pages are not protected.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
            )
            Button(
                onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Turn on accessibility service") }
        }
        if (state.enabled && (!state.adminActive || !state.watcherOn)) {
            OutlinedButton(
                onClick = {
                    gate.require("Allow restricted settings") {
                        OwnerWindow.openAppInfo(context)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Allow restricted settings") }
            Text(
                "Only needed if Android refuses a step above: tap the three dots on that page, then \"Allow restricted settings\".",
                style = MaterialTheme.typography.bodySmall
            )
        }

        HorizontalDivider()
        OutlinedButton(onClick = { showComputerSetup = !showComputerSetup }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showComputerSetup) "Hide setup with a computer" else "Stronger protection with a computer")
        }
        if (showComputerSetup) ComputerSetup(state, ::copy)
        if (state.enabled && state.hardened) {
            SwitchRow(checked = state.debuggingBlocked, onCheckedChange = { on ->
                gate.require(if (on) "Block USB debugging" else "Allow USB debugging") {
                    val done = DeviceOwnerEnforcer.setDebuggingBlocked(context, on)
                    changed(
                        when {
                            !done -> "Android refused this change."
                            on -> "USB debugging is blocked."
                            else -> "USB debugging can be turned on again in Developer options."
                        }
                    )
                }
            }) {
                Text("Block USB debugging")
            }
            Text(
                "With USB debugging a computer can still crash or pause OmniGuard. While it is blocked, a computer cannot " +
                    "rescue this phone either: if the PIN and all codes are lost, only a factory reset helps.",
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (state.enabled) {
            OutlinedButton(
                onClick = {
                    gate.require("Allow system changes for 2 minutes") {
                        OwnerWindow.open(endsOnLeave = false)
                        onMessage("OmniGuard's system pages are open for 2 minutes, or until you come back here.")
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Allow system changes for 2 minutes") }
        }
        if (state.stuckAsChild) {
            OutlinedButton(
                onClick = {
                    gate.require("Use as a shared phone") {
                        ParentCommandEngine.setRole(context, DeviceRole.STANDALONE)
                        changed("This is a shared phone again.")
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Use as a shared phone") }
        }
        if (state.adminActive || state.enabled) {
            TextButton(
                onClick = { gate.require("Remove OmniGuard") { confirmRemoval = true } },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Remove OmniGuard…", color = MaterialTheme.colorScheme.error) }
        }
    }

    if (confirmRemoval) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            title = { Text("Remove OmniGuard?") },
            text = {
                Text("All locks end, paused apps work again, and device admin is given up. Then Android asks to uninstall the app.")
            },
            confirmButton = {
                Button(onClick = {
                    gate.require("Give up protection and uninstall") {
                        confirmRemoval = false
                        scope.launch {
                            val released = withContext(Dispatchers.IO) { SelfProtection.release(context, giveUpAdmin = true) }
                            if (released) {
                                OwnerWindow.open(endsOnLeave = false)
                                runCatching { context.startActivity(Intent(Intent.ACTION_DELETE, packageUri(context))) }
                                changed("Protection is off. OmniGuard can be uninstalled.")
                            } else {
                                changed("Nothing was given up, because an app is still paused. Unlock all apps and try again.")
                            }
                        }
                    }
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ComputerSetup(state: SelfProtectionState, copy: (String, String) -> Unit) {
    val context = LocalContext.current
    if (state.deviceOwner) {
        Text(
            if (state.hardened) "Device Owner is active. Android refuses to uninstall or force stop OmniGuard, also from a computer."
            else "Device Owner is active, but it does not protect OmniGuard yet. Turn on the switch above.",
            style = MaterialTheme.typography.bodySmall
        )
    } else {
        val checks = remember { DeviceOwnerPreflight.checks(DeviceOwnerPreflight.read(context)) }
        val command = remember { DeviceOwnerEnforcer.provisioningCommand(context) }
        Text("Device Owner makes OmniGuard impossible to uninstall. Setting it up needs a computer once.")
        checks.forEach { check ->
            val mark = when (check.ok) { true -> "✓"; false -> "✗"; null -> "?" }
            Text("$mark ${check.text}", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) } }) {
            Text("Open accounts")
        }
        Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { copy("Device Owner command", command) }) { Text("Copy command") }
        DeviceOwnerPreflight.COMMAND_ERRORS.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text(
            "If you cannot remove your accounts, leave this out. The steps above also work without it.",
            style = MaterialTheme.typography.bodySmall
        )
    }
    if (state.canRestoreWatcher) {
        Text("OmniGuard turns its accessibility service on again by itself.", style = MaterialTheme.typography.bodySmall)
    } else {
        val command = remember { AccessibilityKeeper.grantCommand(context) }
        Text(
            "Optional: this lets OmniGuard turn its accessibility service on again when somebody turns it off. It works without removing accounts.",
            style = MaterialTheme.typography.bodySmall
        )
        Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { copy("Permission command", command) }) { Text("Copy permission command") }
    }
}

/** Returns what to tell the owner. */
internal suspend fun switchProtection(context: Context, dao: LockDao, on: Boolean): String {
    if (!on) {
        return if (SelfProtection.release(context, giveUpAdmin = false)) "Protection is off."
        else "Android did not lift the protection. Try again."
    }
    if (!OwnerAuth.isCredentialConfigured(context, dao)) return "Set a Quick PIN or an authenticator first."
    OwnerSetupSecrets.ensureRecoveryCodes(dao)
    SelfProtection.setEnabled(context, true)
    SelfProtection.reconcile(context, dao)
    return when {
        DeviceOwnerEnforcer.isHardened(context) -> "Protected. OmniGuard cannot be uninstalled."
        SelfProtection.isAdminActive(context) && UrlBarGamingWatcher.isWorking(context) -> "Protected by your PIN."
        else -> "Protection is on. Finish the steps below."
    }
}

private fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)
