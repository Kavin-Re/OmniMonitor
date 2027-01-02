package com.omnimonitor.app.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateUtils
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.omnimonitor.app.core.update.ReleaseUpdater.InstallBlocker
import com.omnimonitor.app.core.update.ReleaseUpdater.Progress
import com.omnimonitor.app.core.update.ReleaseUpdater
import com.omnimonitor.app.core.update.UpdateWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Updates of an app from its GitHub releases. Every control goes through [ask], so that OmniGuard can require the owner
 * first. [beforePermissionPage] runs before Android's settings page opens.
 */
@Composable
fun ReleaseUpdateCard(
    updater: ReleaseUpdater,
    schedule: UpdateWorker.Schedule,
    onMessage: (String) -> Unit,
    refreshKey: Any? = null,
    note: String? = null,
    beforePermissionPage: () -> Unit = {},
    ask: (what: String, action: () -> Unit) -> Unit = { _, action -> action() }
) {
    val context = LocalContext.current
    val app = updater.config.appName
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(updater) {
        updater.onResume(context)
        resumes++
        onPauseOrDispose { }
    }
    val installed = remember { context.packageManager.getPackageInfo(context.packageName, 0) }
    val changes by updater.changes.collectAsState()
    val progress by updater.progress.collectAsState()
    var status by remember { mutableStateOf<ReleaseUpdater.Status?>(null) }
    LaunchedEffect(refreshKey, changes, resumes) { status = withContext(Dispatchers.IO) { updater.status(context) } }
    val busy = progress == Progress.CHECKING || progress == Progress.DOWNLOADING

    GroupedSection(title = "App Updates") {
        note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text("Installed: ${installed.versionName} (build ${installed.longVersionCode})")
        status?.let { now ->
            when {
                now.availableTag != null -> StatusPill(text = "Update ${now.availableTag} available", tone = StatusTone.WARNING)
                now.lastCheckUtc > 0L && now.error == null -> StatusPill(text = "Up to date", tone = StatusTone.GOOD)
            }
            Text(lastCheckText(now.lastCheckUtc), style = MaterialTheme.typography.bodySmall)
            if (progress == Progress.WAITING_FOR_USER) {
                Text("Confirm the update in Android's dialog or notification.", style = MaterialTheme.typography.bodySmall)
            }
            if (now.refusedByVerification) {
                Text(
                    updater.verificationRefused,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                OutlinedButton(
                    onClick = {
                        ask("Open Android's page about this") {
                            val page = Intent(Intent.ACTION_VIEW, Uri.parse(ReleaseUpdater.VERIFICATION_HELP_URL))
                            runCatching { context.startActivity(page) }
                                .onFailure { onMessage("Open ${ReleaseUpdater.VERIFICATION_HELP_URL} in a browser.") }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("About This Check") }
            }
            now.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            SwitchRow(checked = now.autoUpdate, onCheckedChange = { on ->
                ask(if (on) "Turn on automatic updates" else "Turn off automatic updates") {
                    updater.setAutoUpdateEnabled(context, on)
                    schedule.sync(context)
                }
            }) {
                Text("Update $app automatically")
            }
            Text(
                if (now.installsSilently) "Checks every 6 hours, downloads on Wi-Fi or mobile data and installs new versions by itself."
                else "Checks every 6 hours and downloads on Wi-Fi or mobile data. Android asks you before it installs a new version.",
                style = MaterialTheme.typography.bodySmall
            )
            when (now.blocker) {
                InstallBlocker.PERMISSION -> {
                    Text(InstallBlocker.PERMISSION.explanation(app), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = {
                            ask("Allow $app to install its updates") {
                                beforePermissionPage()
                                if (!openInstallPermission(context)) {
                                    onMessage("This phone has no direct page for that. Search for \"Install unknown apps\" in Settings.")
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Allow \"Install unknown apps\"") }
                }
                InstallBlocker.POLICY -> Text(
                    InstallBlocker.POLICY.explanation(app),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                null -> if (now.availableTag != null) {
                    val sizeNote = ReleaseUpdater.sizeText(now.availableBytes).let { if (it.isEmpty()) "" else " ($it)" }
                    Button(
                        enabled = !busy,
                        onClick = { ask("Install the $app update") { updater.startInstall(context) } },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (progress == Progress.DOWNLOADING) "Downloading…" else "Download & Install" + sizeNote) }
                }
            }
        }
        OutlinedButton(
            enabled = !busy,
            onClick = { ask("Check for $app updates") { updater.startCheck(context) } },
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (progress == Progress.CHECKING) "Checking…" else "Check for Updates") }
    }
}

private fun lastCheckText(utc: Long): String = if (utc <= 0L) "Not checked yet" else
    "Last check: " + DateUtils.getRelativeTimeSpanString(utc, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)

private fun openInstallPermission(context: Context): Boolean = listOf(
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null)),
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
).any { intent -> runCatching { context.startActivity(intent) }.isSuccess }
