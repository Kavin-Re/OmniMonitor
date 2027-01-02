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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SelfProtectionState(
    val loaded: Boolean = false,
    val enabled: Boolean = false,
    val adminActive: Boolean = false,
    val watcherOn: Boolean = false,
    val deviceOwner: Boolean = false,
    val hardened: Boolean = false,
    val canRestoreWatcher: Boolean = false,
    val hasCredential: Boolean = false,
    val stuckAsChild: Boolean = false,
    val debuggingBlocked: Boolean = false,
    val watcherForbidden: Boolean = false,
    val lockedDown: Boolean = false,
    val settingsNeedPin: Boolean = false,
    /** What was taken away without the PIN and is still missing. */
    val lostAccess: GuardAccess? = null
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
            loaded = true,
            enabled = SelfProtection.isEnabled(context),
            adminActive = SelfProtection.isAdminActive(context),
            watcherOn = UrlBarGamingWatcher.isWorking(context),
            deviceOwner = DeviceOwnerEnforcer.isDeviceOwner(context),
            hardened = DeviceOwnerEnforcer.isHardened(context),
            watcherForbidden = AdvancedProtection.blocksWatcher(context),
            lockedDown = SelfProtection.isLockedDown(context),
            lostAccess = GuardAccess.entries.firstOrNull { it.isLost(context) && !it.isOn(context) },
            settingsNeedPin = SelfProtection.settingsNeedPin(context),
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
    LaunchedEffect(refreshKey, changes) { state = withContext(ScreenWork.dispatcher) { SelfProtectionState.read(context, dao) } }

    fun changed(message: String) {
        changes++
        onMessage(message)
        onChanged()
    }

    val adminRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        OwnerSession.onPickerResult()
        changed(
            if (SelfProtection.isAdminActive(context)) "Uninstall protection is on."
            else "Uninstall protection is still off. If Android said \"Restricted setting\", use \"Android Refused? Fix It\" below."
        )
    }

    fun copy(label: String, command: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, command))
        onMessage("Copied.")
    }

    // In the family app the console stays visible while it is locked. Nobody but the parent reads there how to remove OmniGuard.
    val ownerSeconds by rememberOwnerSessionSeconds()
    val isOpen = state.loaded && (!state.hasCredential || ownerSeconds > 0L)
    LaunchedEffect(isOpen) { if (!isOpen) confirmRemoval = false }
    GroupedSection(title = "Protect OmniGuard") {
        if (!isOpen) {
            if (state.loaded) {
                Text("Unlock to see and change this.", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { gate.require("Unlock the console") {} }, modifier = Modifier.fillMaxWidth()) { Text("Unlock") }
            }
            return@GroupedSection
        }
        val (summary, tone) = state.summary
        StatusPill(text = summary, tone = tone)
        SwitchRow(checked = state.enabled, onCheckedChange = { on ->
            gate.require(if (on) "Protect OmniGuard from being removed" else "Stop protecting OmniGuard") {
                scope.launch {
                    changed(withContext(ScreenWork.dispatcher) { switchProtection(context, dao, on) })
                }
            }
        }) {
            SwitchLabel("Nobody removes OmniGuard without the PIN", "Also covers stopping it or turning it off in Settings")
        }
        if (!state.hasCredential) {
            Text("Set a parent PIN or codes from a second phone first.", style = MaterialTheme.typography.bodySmall)
        }
        if (state.enabled && !state.adminActive) {
            Text(
                if (state.lockedDown) "Uninstall protection was turned off without the PIN. Android Settings stays closed until it is on again."
                else "One step is missing. OmniGuard can still be uninstalled.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
            )
            Button(
                onClick = {
                    OwnerSession.keepThroughPicker()
                    OwnerWindow.open(endsOnLeave = true)
                    runCatching { adminRequest.launch(SelfProtection.requestAdminIntent(context)) }
                        .onFailure { OwnerSession.onPickerResult() }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Turn On Uninstall Protection") }
        }
        if (state.enabled && !state.watcherOn && state.watcherForbidden) {
            Text(AdvancedProtection.WHY_WATCHER_IS_OFF, style = MaterialTheme.typography.bodySmall)
        } else if (state.enabled && !state.watcherOn) {
            Text(
                if (state.lockedDown) "The accessibility service was turned off without the PIN. Android Settings stays closed until it is on again."
                else "OmniGuard cannot see which page is open, so its settings pages are not protected.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
            )
            Button(
                onClick = {
                    OwnerWindow.open(endsOnLeave = true)
                    runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Turn On in Accessibility") }
        }
        state.lostAccess?.takeIf { state.enabled }?.let { lost ->
            Text(
                "${lost.label} was turned off without the PIN. Android Settings stays closed until it is on again.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
            )
            Button(
                onClick = {
                    OwnerWindow.open(endsOnLeave = true)
                    runCatching { context.startActivity(lost.settingsIntent(context)) }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Turn On ${lost.label}") }
        }
        if (state.enabled && (!state.adminActive || !state.watcherOn)) {
            OutlinedButton(
                onClick = {
                    gate.require("Allow restricted settings") {
                        OwnerWindow.openAppInfo(context)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Android Refused? Fix It") }
            Text(
                "Tap the three dots on the next page, then \"Allow restricted settings\".",
                style = MaterialTheme.typography.bodySmall
            )
        }

        HorizontalDivider()
        OutlinedButton(onClick = { showComputerSetup = !showComputerSetup }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showComputerSetup) "Hide Computer Setup" else "Stronger Protection With a Computer")
        }
        if (showComputerSetup) ComputerSetup(state, ::copy) {
            gate.require("Open Accounts") {
                OwnerSession.keepThroughPicker()
                OwnerWindow.open(endsOnLeave = true)
                runCatching { context.startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) }
            }
        }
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
                SwitchLabel("Block control by a computer", "Turns off USB debugging")
            }
            Text(
                "With USB debugging on, a computer can still crash or pause OmniGuard. While it is blocked, a computer cannot " +
                    "rescue this phone either: if the PIN and all codes are lost, only a factory reset helps.",
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (state.enabled) {
            SwitchRow(checked = state.settingsNeedPin, onCheckedChange = { on ->
                gate.require(if (on) "Ask for the PIN before Android Settings" else "Open Android Settings without the PIN") {
                    SelfProtection.setSettingsNeedPin(context, on)
                    changed(if (on) "Android Settings needs the PIN now." else "Android Settings opens without the PIN again.")
                }
            }) {
                SwitchLabel("Ask for the PIN before all of Settings", "The strongest choice without a computer. Everybody needs the PIN, also for Wi-Fi.")
            }
            OutlinedButton(
                onClick = {
                    gate.require("Allow system changes for 2 minutes") {
                        OwnerWindow.open(endsOnLeave = false)
                        onMessage("OmniGuard's pages in Android Settings are open for 2 minutes, or until you come back here.")
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Open OmniGuard's Settings Pages for 2 Minutes") }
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
            ) { Text("Use as a Shared Phone") }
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
                Text("All limits end and closed apps work again. Then Android asks to uninstall the app.")
            },
            confirmButton = {
                Button(onClick = {
                    gate.require("Give up protection and uninstall") {
                        confirmRemoval = false
                        scope.launch {
                            val released = withContext(ScreenWork.dispatcher) { SelfProtection.release(context, giveUpAdmin = true) }
                            if (released) {
                                OwnerWindow.open(endsOnLeave = false)
                                runCatching { context.startActivity(Intent(Intent.ACTION_DELETE, packageUri(context))) }
                                changed("Protection is off. OmniGuard can be uninstalled.")
                            } else {
                                changed("Nothing was given up, because an app is still closed. Use \"Open All Closed Apps\" under Technical Diagnostics and try again.")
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
private fun ComputerSetup(state: SelfProtectionState, copy: (String, String) -> Unit, openAccounts: () -> Unit) {
    val context = LocalContext.current
    if (state.deviceOwner) {
        Text(
            if (state.hardened) "The strongest lock (Device Owner) is on. Android refuses to uninstall or force stop OmniGuard, also from a computer."
            else "The strongest lock (Device Owner) is set up, but it does not protect OmniGuard yet. Turn on the switch above.",
            style = MaterialTheme.typography.bodySmall
        )
    } else {
        val checks = remember { DeviceOwnerPreflight.checks(DeviceOwnerPreflight.read(context)) }
        val command = remember { DeviceOwnerEnforcer.provisioningCommand(context) }
        Text("Android's strongest lock is called Device Owner. With it OmniGuard cannot be uninstalled at all. Setting it up needs a computer once.")
        checks.forEach { check ->
            val mark = when (check.ok) { true -> "✓"; false -> "✗"; null -> "?" }
            Text("$mark ${check.text}", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(onClick = openAccounts) {
            Text("Open Accounts")
        }
        Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { copy("Device Owner command", command) }) { Text("Copy Command") }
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
        OutlinedButton(onClick = { copy("Permission command", command) }) { Text("Copy Permission Command") }
    }
}

/** Returns what to tell the owner. */
internal suspend fun switchProtection(context: Context, dao: LockDao, on: Boolean): String {
    if (!on) {
        return if (SelfProtection.release(context, giveUpAdmin = false)) "Protection is off."
        else "Android did not lift the protection. Try again."
    }
    if (!OwnerAuth.isCredentialConfigured(context, dao)) return "Set a parent PIN or codes from a second phone first."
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
