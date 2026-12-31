package com.omnimonitor.app.feature.lockout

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.omniguard.app.AppUpdateWorker
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.feature.lockout.AppUpdateManager.InstallBlocker
import com.omnimonitor.app.feature.lockout.AppUpdateManager.Progress
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Updates of OmniGuard from its GitHub releases. Every control asks for the owner first. */
@Composable
fun AppUpdateCard(gate: OwnerGateState, refreshKey: Any?, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val changes by AppUpdateManager.changes.collectAsState()
    val progress by AppUpdateManager.progress.collectAsState()
    var status by remember { mutableStateOf<AppUpdateManager.Status?>(null) }
    LaunchedEffect(refreshKey, changes) { status = withContext(Dispatchers.IO) { AppUpdateManager.status(context) } }
    val busy = progress == Progress.CHECKING || progress == Progress.DOWNLOADING

    GroupedSection(title = "App Updates") {
        Text("Installed: ${BuildConfig.VERSION_NAME} (version code ${BuildConfig.VERSION_CODE})")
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
                    AppUpdateManager.VERIFICATION_REFUSED,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                OutlinedButton(
                    onClick = {
                        gate.require("Open Android's page about this") {
                            val page = Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdateManager.VERIFICATION_HELP_URL))
                            runCatching { context.startActivity(page) }
                                .onFailure { onMessage("Open ${AppUpdateManager.VERIFICATION_HELP_URL} in a browser.") }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("About This Check") }
            }
            now.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            SwitchRow(checked = now.autoUpdate, onCheckedChange = { on ->
                gate.require(if (on) "Turn on automatic updates" else "Turn off automatic updates") {
                    AppUpdateManager.setAutoUpdateEnabled(context, on)
                    AppUpdateWorker.sync(context)
                }
            }) {
                Text("Update OmniGuard automatically")
            }
            Text(
                if (now.deviceOwner) "Checks once a day on Wi-Fi and installs new versions by itself."
                else "Checks once a day on Wi-Fi. Android asks you before it installs a new version.",
                style = MaterialTheme.typography.bodySmall
            )
            when (now.blocker) {
                InstallBlocker.PERMISSION -> {
                    Text(InstallBlocker.PERMISSION.explanation, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = {
                            gate.require("Allow OmniGuard to install its updates") {
                                // On a child's phone the settings page would be closed again at once.
                                OwnerWindow.open(endsOnLeave = true)
                                if (!openInstallPermission(context)) {
                                    onMessage("This phone has no direct page for that. Search for \"Install unknown apps\" in Settings.")
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Allow \"Install unknown apps\"") }
                }
                InstallBlocker.POLICY -> Text(
                    InstallBlocker.POLICY.explanation,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                null -> if (now.availableTag != null) {
                    Button(
                        enabled = !busy,
                        onClick = { gate.require("Install the OmniGuard update") { AppUpdateManager.startInstall(context) } },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (progress == Progress.DOWNLOADING) "Downloading…" else "Download & Install") }
                }
            }
        }
        OutlinedButton(
            enabled = !busy,
            onClick = { gate.require("Check for OmniGuard updates") { AppUpdateManager.startCheck(context) } },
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
