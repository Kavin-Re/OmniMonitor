package com.omnimonitor.app.ui.screens

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.core.permissions.PermissionStep

/** What the user can allow. Every step is asked for by a dialog or opens the page with its switch. */
@Composable
fun SetupWizardScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    fun read() = PermissionStep.entries.filter { it.isGranted(context) }.toSet()
    var granted by remember { mutableStateOf(read()) }
    // The settings pages give no result.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted = read() }

    fun openSettings(step: PermissionStep) {
        runCatching { context.startActivity(step.settingsIntent(context)) }
            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    var asked by rememberSaveable { mutableStateOf<PermissionStep?>(null) }
    val dialog = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = read()
        val step = asked ?: return@rememberLauncherForActivityResult
        // Refused for good: Android answers without a dialog, and only the settings page helps.
        val canAskAgain = step.permissions.any { (context as? Activity)?.shouldShowRequestPermissionRationale(it) == true }
        if (step !in granted && !canAskAgain) openSettings(step)
        asked = null
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("What OmniMonitor may see", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "${granted.size} of ${PermissionStep.entries.size} allowed. All of it is optional and stays on this phone.",
                style = MaterialTheme.typography.bodySmall
            )
            if (Build.VERSION.SDK_INT >= 33 && PermissionStep.NOTIFICATION_ACCESS !in granted) {
                Text(
                    "If Android calls a setting restricted: open App Info, tap the three dots, then \"Allow restricted settings\".",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        items(PermissionStep.entries, key = { it.name }) { step ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(step.title, fontWeight = FontWeight.SemiBold)
                        Text(step.unlocks, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        enabled = step !in granted,
                        onClick = {
                            if (step.permissions.isEmpty()) openSettings(step) else {
                                asked = step
                                dialog.launch(step.permissions.toTypedArray())
                            }
                        }
                    ) { Text(if (step in granted) "Allowed" else "Allow") }
                }
            }
        }
    }
}
