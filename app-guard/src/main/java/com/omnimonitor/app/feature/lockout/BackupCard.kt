package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.resilience.ProcessRestarter
import com.omnimonitor.app.ui.components.GroupedSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val BACKUP_PASSPHRASE_TAG = "backup_passphrase"
const val BACKUP_REPEAT_TAG = "backup_passphrase_repeat"

/** Saves and restores the backup. Create it at the top of a screen, so that a scrolled list does not drop a result. */
@Stable
class BackupActions internal constructor(private val context: Context, private val onMessage: (String) -> Unit) {
    /** Not tied to the screen: a restore that has begun must reach its end. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal lateinit var saveFile: ActivityResultLauncher<String>
    internal lateinit var openFile: ActivityResultLauncher<Array<String>>

    var passphrase by mutableStateOf("")
    var repeat by mutableStateOf("")
    var lastExportUtc by mutableLongStateOf(GuardBackup.lastExportUtc(context))
        private set
    var busy by mutableStateOf(false)
        private set

    /** Call only for the owner. */
    fun chooseExportFile() = when {
        passphrase.length < GuardBackup.MIN_PASSPHRASE -> onMessage("Enter a passphrase of at least 6 characters first.")
        // A typing mistake in a hidden field would make the backup unreadable for good.
        repeat != passphrase -> onMessage("Enter the same password in both fields. Nobody can recover it for you.")
        else -> launch(saveFile, "omniguard_backup.ombk")
    }

    /** Call only for the owner, or on a phone that has no owner yet. */
    fun chooseRestoreFile() = when {
        passphrase.length < GuardBackup.MIN_PASSPHRASE -> onMessage("Enter the password of the backup first.")
        else -> launch(openFile, arrayOf("*/*"))
    }

    private fun <T> launch(picker: ActivityResultLauncher<T>, input: T) {
        OwnerSession.keepThroughPicker()
        runCatching { picker.launch(input) }.onFailure {
            OwnerSession.onPickerResult()
            onMessage("This phone has no app for choosing files.")
        }
    }

    internal fun export(uri: Uri?) {
        OwnerSession.onPickerResult()
        if (uri == null) return
        if (passphrase.length < GuardBackup.MIN_PASSPHRASE) {
            onMessage("Nothing was saved, because Android closed the app meanwhile. Enter the password and save again.")
            return
        }
        val secret = passphrase.toCharArray()
        work {
            val result = withContext(ScreenWork.dispatcher) {
                runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("The chosen file cannot be written.")
                    out.use { GuardBackup.export(context, it, secret) }
                    val saved = context.contentResolver.openInputStream(uri) ?: error("The saved file cannot be read back.")
                    saved.use { GuardBackup.verify(context, it, secret) }
                    GuardBackup.rememberExport(context)
                }
            }
            result.onSuccess {
                lastExportUtc = GuardBackup.lastExportUtc(context)
                passphrase = ""
                repeat = ""
                onMessage("Encrypted backup saved and checked. Copy the file off this phone and keep the password.")
            }.onFailure { onMessage("Backup export failed: ${it.message}") }
        }
    }

    internal fun restore(uri: Uri?, onRestored: () -> Unit) {
        OwnerSession.onPickerResult()
        if (uri == null) return
        if (passphrase.length < GuardBackup.MIN_PASSPHRASE) {
            onMessage("Nothing was restored, because Android closed the app meanwhile. Enter the password and try again.")
            return
        }
        val secret = passphrase.toCharArray()
        work {
            val result = withContext(ScreenWork.dispatcher) {
                runCatching {
                    // The picker can stay open longer than the owner session lasts.
                    check(OwnerAuth.isAuthorized(context, AppDatabase.getInstance(context).lockDao())) {
                        "Unlock OmniGuard again first."
                    }
                    val input = context.contentResolver.openInputStream(uri) ?: error("The chosen file cannot be read.")
                    input.use { GuardBackup.restore(context, it, secret) }
                }
            }
            result.onSuccess { onRestored() }.onFailure { onMessage("Nothing was restored: ${it.message}") }
        }
    }

    private fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
            } finally {
                busy = false
            }
        }
    }
}

@Composable
fun rememberBackupActions(
    onRestored: (Context) -> Unit = ProcessRestarter::restart,
    onMessage: (String) -> Unit
): BackupActions {
    val context = LocalContext.current.applicationContext
    val currentOnMessage by rememberUpdatedState(onMessage)
    val actions = remember { BackupActions(context) { currentOnMessage(it) } }
    actions.saveFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"), actions::export
    )
    actions.openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        actions.restore(uri) { onRestored(context) }
    }
    return actions
}

/** On the Guard tab for every role and in both apps. */
@Composable
fun BackupCard(gate: OwnerGateState, actions: BackupActions) {
    GroupedSection(title = "Backup") {
        Text(
            "Saves all limits, rules and the history in one locked file. The PIN and other codes are not in it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(lastExportText(actions.lastExportUtc), style = MaterialTheme.typography.bodySmall)
        // Each way needs other fields, so they come only after the choice.
        var saves by rememberSaveable { mutableStateOf<Boolean?>(null) }
        fun open(save: Boolean?) {
            saves = save
            actions.passphrase = ""
            actions.repeat = ""
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = saves == true, onClick = { open(true.takeIf { saves != true }) }, label = { Text("Save Backup") })
            FilterChip(selected = saves == false, onClick = { open(false.takeIf { saves != false }) }, label = { Text("Restore Backup") })
        }
        when (saves) {
            true -> {
                PassphraseField(actions.passphrase, { actions.passphrase = it }, "New backup password (6+ characters)", BACKUP_PASSPHRASE_TAG)
                PassphraseField(actions.repeat, { actions.repeat = it }, "Repeat the password", BACKUP_REPEAT_TAG)
                Button(
                    enabled = !actions.busy,
                    onClick = { gate.require("Save a backup") { actions.chooseExportFile() } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Choose Where to Save") }
            }
            false -> {
                PassphraseField(actions.passphrase, { actions.passphrase = it }, "Password of the backup", BACKUP_PASSPHRASE_TAG)
                Text("The settings on this phone are replaced.", style = MaterialTheme.typography.bodySmall)
                Button(
                    enabled = !actions.busy,
                    onClick = { gate.require("Restore a backup") { actions.chooseRestoreFile() } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Choose the Backup File") }
            }
            null -> Unit
        }
    }
}

@Composable
internal fun PassphraseField(value: String, onChange: (String) -> Unit, label: String, tag: String) = OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    singleLine = true,
    visualTransformation = PasswordVisualTransformation(),
    modifier = Modifier.fillMaxWidth().testTag(tag)
)

/** What came back, and what the owner still has to do. */
@Composable
internal fun RestoreNoticeContent(notice: GuardBackup.RestoreNotice) {
    notice.restored.forEach { Text("✓  $it", style = MaterialTheme.typography.bodySmall) }
    Text("Still to do", style = MaterialTheme.typography.titleSmall)
    notice.steps.forEach { Text("•  $it", style = MaterialTheme.typography.bodySmall) }
}

private fun lastExportText(utc: Long): String = if (utc <= 0L) "No backup saved yet" else
    "Last backup: " + DateUtils.getRelativeTimeSpanString(utc, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)

/** Test builds have another key than releases, so the first release cannot be installed over one. */
internal fun needsBackupBeforeRelease(lastExportUtc: Long, isTestBuild: Boolean = BuildConfig.DEBUG): Boolean =
    isTestBuild && lastExportUtc <= 0L
