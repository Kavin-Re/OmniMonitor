package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.ui.components.SwitchRow
import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omniguard.app.RootShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.notifications.NotificationAccess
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
    var asksForNotifications by rememberSaveable { mutableStateOf(false) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onFinished() }
    fun finishOrAsk() {
        if (NotificationAccess.canAsk(context as? Activity)) asksForNotifications = true else onFinished()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            if (restored != null) "Backup Restored" else "Set Up OmniGuard",
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        when {
            // The app was left with codes on screen. The console asks for the PIN before showing them.
            codes.isNotEmpty() && !ownerUnlocked -> LaunchedEffect(Unit) { onOpenConsole() }
            codes.isNotEmpty() -> GroupedSection(title = "Save your recovery codes") {
                RecoveryCodesPanel(codes, "Saved, Continue") {
                    OwnerSetupSecrets.markRecoveryCodesSaved()
                    finishOrAsk()
                }
            }
            asksForNotifications -> GroupedSection(title = "Turn on time reminders") {
                Text(
                    "OmniGuard says when 5 minutes and 1 minute are left, and shows when Parent Mode is on. Without " +
                        "notifications, games seem to close without a warning.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Button(
                    onClick = {
                        NotificationAccess.markAsked(context)
                        notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Allow Notifications") }
                TextButton(onClick = onFinished, modifier = Modifier.fillMaxWidth()) { Text("Not Now") }
            }
            restored != null -> NewPinAfterRestore(restored, ::finishOrAsk)
            else -> NewSetup(::finishOrAsk, onOpenConsole, onRestored)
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
        NewPinFields(newPin, "New parent PIN, 4 to 8 digits")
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
        ) { Text("Save PIN and Continue") }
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
        "For a phone that you and your child share. Games and videos get a daily limit. Calls, messages, banking and work " +
            "stay open.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(16.dp))
    GroupedSection(title = "1. Choose a parent PIN") {
        Text(
            "Your child should not know it. You need it to add time, pause the limits or change them.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        NewPinFields(newPin, "Parent PIN, 4 to 8 digits")
    }
    Spacer(Modifier.height(12.dp))
    GroupedSection(title = "2. Time per day") {
        MinuteChips(listOf(30, 60, 90, 120), limitMins) { limitMins = it }
        Text(
            "For all games and limited apps together. You can change it at any time.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    Spacer(Modifier.height(12.dp))
    GroupedSection(title = "3. What counts besides games") {
        SwitchRow(checked = includeYoutube, onCheckedChange = { includeYoutube = it }) { SwitchLabel("YouTube", "In the app and in browsers") }
        SwitchRow(checked = includeSpotify, onCheckedChange = { includeSpotify = it }) { SwitchLabel("Spotify") }
        SwitchRow(checked = protectItself, onCheckedChange = { protectItself = it }) {
            SwitchLabel("Keep OmniGuard installed", "Asks for the PIN before it can be removed")
        }
    }
    Spacer(Modifier.height(12.dp))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(
            onClick = {
                setupMsg = newPin.problem
                if (setupMsg != null) return@Button
                scope.launch {
                    if (!isAllowed()) {
                        setupMsg = "This phone already has a lock. Tap \"Skip for Now\" and unlock it there first."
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
            Text("Save and Continue")
        }
        setupMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Text(
            "Next: your recovery codes, then the permissions that Android asks for, one at a time.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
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
                        else restoreMsg = "This phone already has a lock. Tap \"Skip for Now\" and unlock it there first."
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (backup.busy) "Restoring…" else "Choose the Backup File") }
            restoreMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    } else {
        OutlinedButton(onClick = { restoreOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("I Have a Backup") }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        TextButton(onClick = onOpenConsole) { Text("Skip for Now") }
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
