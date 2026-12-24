package com.omnimonitor.app.feature.lockout

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity

@Composable
fun LockoutScreen(
    rules: List<LockRuleEntity>,
    usages: List<LockPoolUsageEntity>,
    activeSuspensions: List<LockSuspensionEntity>,
    activePipJournals: List<PipAppOpJournalEntity>,
    partnerModeEnabled: Boolean,
    drillModeEnabled: Boolean,
    onToggleDrillMode: (Boolean) -> Unit,
    onReleaseAllLocks: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showAdbRecoverySheet by remember { mutableStateOf(false) }

    // Apply FLAG_SECURE when Partner Mode is enabled
    DisposableEffect(partnerModeEnabled) {
        val window = (context as? Activity)?.window
        if (partnerModeEnabled) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (partnerModeEnabled) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Game Lockout & Focus Guard",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Union pooled budgets, DST-safe cycles, TOTP loosening gate & emergency recovery.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Drill Mode (Rehearsal)", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Simulates warnings & lock prompts without suspending apps.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(checked = drillModeEnabled, onCheckedChange = onToggleDrillMode)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onReleaseAllLocks) {
                            Text("Release All OmniMonitor Locks")
                        }
                        OutlinedButton(onClick = { showAdbRecoverySheet = !showAdbRecoverySheet }) {
                            Text(if (showAdbRecoverySheet) "Hide ADB Sheet" else "ADB Recovery")
                        }
                    }
                }
            }
        }

        if (showAdbRecoverySheet) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("ADB Emergency Recovery Commands", fontWeight = FontWeight.Bold)
                        val cmds = buildList {
                            if (activeSuspensions.isEmpty()) {
                                add("adb shell pm unsuspend --user 0 <package>")
                            } else {
                                activeSuspensions.forEach {
                                    add("adb shell pm unsuspend --user ${it.userSerial} ${it.packageName}")
                                }
                            }
                            if (activePipJournals.isEmpty()) {
                                add("adb shell cmd appops set --uid <uid> PICTURE_IN_PICTURE allow")
                            } else {
                                activePipJournals.forEach {
                                    add("adb shell cmd appops set --uid ${it.uid} PICTURE_IN_PICTURE allow # ${it.packageName}")
                                }
                            }
                        }
                        cmds.forEach { cmd ->
                            Text(cmd, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        items(rules, key = { it.ruleId }) { rule ->
            val usage = usages.firstOrNull {
                it.ruleId == rule.ruleId && it.packageName == LockPolicyEngine.UNION_PACKAGE
            }
            val usedMin = (usage?.usedMs ?: 0L) / 60_000L
            val budgetMin = rule.dailyBudgetMs / 60_000L
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(rule.name, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text("Used: $usedMin / $budgetMin min • Reset: ${rule.resetHour}:00 (${rule.zoneId})")
                    Text(
                        text = "Status: ${if (rule.enabled) "Active" else "Paused"} • Strict: ${rule.strictMode}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}
