package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.ui.components.SwitchRow
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.unit.dp
import com.omniguard.app.RootShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.resilience.ProcessRestarter
import com.omnimonitor.app.ui.components.GroupedSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The first screen of a new installation, and the last step after a backup was restored on one. */
@Composable
fun FirstRunSetupScreen(
    ownerUnlocked: Boolean,
    onFinished: () -> Unit,
    onOpenConsole: () -> Unit,
    onRestored: (Context) -> Unit = ProcessRestarter::restart
) {
    val context = LocalContext.current
    val codes by OwnerSetupSecrets.recoveryCodes.collectAsState()
    val restored = remember { GuardBackup.notice(context)?.takeIf { it.needsPin } }
    SecureWindowEffect(codes.isNotEmpty())
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            if (restored != null) "Backup Restored" else "OmniGuard • Shared Phone Setup",
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        when {
            // The app was left with codes on screen. The console asks for the PIN before showing them.
            codes.isNotEmpty() && !ownerUnlocked -> LaunchedEffect(Unit) { onOpenConsole() }
            codes.isNotEmpty() -> GroupedSection(title = "Save your recovery codes") {
                RecoveryCodesPanel(codes, "Saved — Open OmniGuard") {
                    OwnerSetupSecrets.markRecoveryCodesSaved()
                    onFinished()
                }
            }
            restored != null -> NewPinAfterRestore(restored, onFinished)
            else -> NewSetup(onFinished, onOpenConsole, onRestored)
        }
    }
}

/** A PIN is never in a backup. Until there is a new one, nothing protects what was restored. */
@Composable
private fun NewPinAfterRestore(notice: GuardBackup.RestoreNotice, onFinished: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val newPin = remember { NewPinState() }
    var message by remember { mutableStateOf<String?>(null) }
    GroupedSection(title = "Choose a new PIN") {
        Text("The PIN is not part of a backup. Earlier recovery codes that were not used yet still work.", style = MaterialTheme.typography.bodySmall)
        NewPinFields(newPin, "New Quick PIN (4–8 digits)")
        Button(
            onClick = {
                message = newPin.problem
                if (message == null) scope.launch {
                    val dao = AppDatabase.getInstance(context).lockDao()
                    withContext(Dispatchers.IO) { GuardBackup.finishWithNewPin(context, dao, newPin.pin) }
                    if (OwnerSetupSecrets.recoveryCodes.value.isEmpty()) onFinished()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Set PIN & Open OmniGuard") }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
    Spacer(Modifier.height(12.dp))
    GroupedSection(title = "What came back") { RestoreNoticeContent(notice) }
}

@Composable
private fun NewSetup(onFinished: () -> Unit, onOpenConsole: () -> Unit, onRestored: (Context) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val newPin = remember { NewPinState() }
    var includeYoutube by remember { mutableStateOf(true) }
    var includeSpotify by remember { mutableStateOf(true) }
    var limitMins by remember { mutableIntStateOf(60) }
    var protectItself by remember { mutableStateOf(true) }
    var setupMsg by remember { mutableStateOf<String?>(null) }
    var restoreOpen by remember { mutableStateOf(false) }
    var restoreMsg by remember { mutableStateOf<String?>(null) }
    val backup = rememberBackupActions(onRestored) { restoreMsg = it }
    val hasRoot = remember { RootShellExecutor.hasSuBinary() }

    /** This screen also opens when an authenticator lock exists but no PIN does. */
    suspend fun isAllowed() = withContext(Dispatchers.IO) {
        OwnerAuth.isAuthorized(context, AppDatabase.getInstance(context).lockDao())
    }

    Text(
        "Set a PIN. Games and videos follow a daily limit, and your PIN pauses the limits until the phone locks.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(16.dp))
    GroupedSection(title = "Shared Phone Defaults") {
        NewPinFields(newPin, "4–8 Digit Quick PIN")
        SwitchRow(checked = includeYoutube, onCheckedChange = { includeYoutube = it }) {
            Text("Include YouTube (App + Browser)")
        }
        SwitchRow(checked = includeSpotify, onCheckedChange = { includeSpotify = it }) {
            Text("Include Spotify")
        }
        SwitchRow(checked = protectItself, onCheckedChange = { protectItself = it }) {
            Text("Ask for the PIN before OmniGuard can be removed")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(30, 60, 90).forEach { m ->
                if (limitMins == m) {
                    Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("${m}m") }
                } else {
                    OutlinedButton(onClick = { limitMins = m }, modifier = Modifier.weight(1f)) { Text("${m}m") }
                }
            }
        }
        Button(
            onClick = {
                setupMsg = newPin.problem
                if (setupMsg != null) return@Button
                scope.launch {
                    if (!isAllowed()) {
                        setupMsg = "This phone already has a lock. Open the full console and unlock it there first."
                        return@launch
                    }
                    val report = withContext(Dispatchers.IO) {
                        setUpSharedPhone(context, newPin.pin, includeYoutube, includeSpotify, limitMins, protectItself, hasRoot)
                    }
                    report?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                    if (OwnerSetupSecrets.recoveryCodes.value.isEmpty()) onFinished()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (hasRoot) "Enable Shared Phone + Root Guard" else "Enable Shared Phone Mode")
        }
        setupMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
    Spacer(Modifier.height(8.dp))
    if (restoreOpen) {
        GroupedSection(title = "Restore a Backup") {
            PassphraseField(backup.passphrase, { backup.passphrase = it }, "Passphrase of the backup", BACKUP_PASSPHRASE_TAG)
            Button(
                enabled = !backup.busy,
                onClick = {
                    scope.launch {
                        if (isAllowed()) backup.chooseRestoreFile()
                        else restoreMsg = "This phone already has a lock. Open the full console and unlock it there first."
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (backup.busy) "Restoring…" else "Choose the .ombk File") }
            restoreMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    } else {
        OutlinedButton(onClick = { restoreOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("Restore a Backup") }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        TextButton(onClick = onOpenConsole) { Text("Open Full Guard Console") }
    }
}

/** Returns what the root setup reported, if there was one. */
private suspend fun setUpSharedPhone(
    context: Context, pin: String, includeYoutube: Boolean, includeSpotify: Boolean, limitMins: Int, protectItself: Boolean,
    hasRoot: Boolean
): String? {
    val dao = AppDatabase.getInstance(context).lockDao()
    ParentCommandEngine.setLocalParentPin(context, pin)
    GameLockoutCoordinator.activateSharedDeviceDefaults(context, includeSpotify = includeSpotify, includeYoutube = includeYoutube)
    dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)?.let { rule ->
        dao.upsertRule(rule.copy(dailyBudgetMs = limitMins * 60_000L, weekendOnly = false, updatedAtUtc = System.currentTimeMillis()))
    }
    val report = if (hasRoot) RootShellExecutor.bootstrapSharedPhonePermissions(context) else null
    OwnerSession.open()
    OwnerSetupSecrets.ensureRecoveryCodes(dao)
    if (protectItself) {
        SelfProtection.setEnabled(context, true)
        SelfProtection.reconcile(context, dao)
    }
    return report
}
