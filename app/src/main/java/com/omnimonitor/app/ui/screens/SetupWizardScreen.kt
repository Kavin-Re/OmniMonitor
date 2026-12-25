package com.omnimonitor.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

data class SetupWizardStep(
    val id: String,
    val title: String,
    val description: String,
    val granted: Boolean,
    val optional: Boolean = false
)

@Composable
fun SetupWizardScreen(
    steps: List<SetupWizardStep>,
    onGrantStep: (String) -> Unit,
    appExperienceMode: com.omnimonitor.app.core.datastore.AppExperienceMode = com.omnimonitor.app.core.datastore.AppExperienceMode.FULL_MONITOR,
    onSelectAppExperienceMode: (com.omnimonitor.app.core.datastore.AppExperienceMode) -> Unit = {},
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                text = "OmniMonitor Setup Wizard",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            val completed = steps.count { it.granted }
            Text(
                text = "$completed of ${steps.size} capabilities configured",
                style = MaterialTheme.typography.bodySmall
            )
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose Your App Mode", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Focus & Shared Mode opens directly to Focus Guard with a 3-tab bar. Full Monitor shows all device telemetry.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        com.omnimonitor.app.core.datastore.AppExperienceMode.entries.forEach { mode ->
                            val selected = appExperienceMode == mode
                            val label = if (mode == com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST) "Focus & Shared" else "Full Monitor"
                            if (selected) {
                                Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(label) }
                            } else {
                                androidx.compose.material3.OutlinedButton(
                                    onClick = { onSelectAppExperienceMode(mode) },
                                    modifier = Modifier.weight(1f)
                                ) { Text(label) }
                            }
                        }
                    }
                }
            }
        }
        items(steps, key = { it.id }) { step ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = step.title + if (step.optional) " (Optional)" else "",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(step.description, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        onClick = { onGrantStep(step.id) },
                        enabled = !step.granted
                    ) {
                        Text(if (step.granted) "Granted" else "Configure")
                    }
                }
            }
        }
    }
}
