package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.resilience.OemCompatibilityRegistry
import com.omnimonitor.app.ui.components.GroupedSection

/** The one card that leads through the setup. It shows one step at a time and goes away when nothing is left. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SetupPlanCard(
    plan: SetupPlan,
    busy: Boolean,
    /** Of the last lock test, if it did not pass. */
    problem: String?,
    onStep: (SetupStep) -> Unit,
    onDone: (SetupStep) -> Unit,
    modifier: Modifier = Modifier
) {
    if (!plan.isVisible) return
    var showsAll by remember { mutableStateOf(false) }
    val step = plan.next
    GroupedSection(title = if (step == null) "Website watching is off" else "Setup • ${plan.position} of ${plan.steps.size}", modifier = modifier) {
        if (step != null) {
            Text(step.title, style = MaterialTheme.typography.titleSmall)
            val why = if (step == SetupStep.MAKER) OemCompatibilityRegistry.evaluate().recommendedAction else step.why
            Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (step == SetupStep.PROOF && problem != null) {
                Text(problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = { onStep(step) }) { Text(if (busy) "Testing…" else step.button) }
                // Android does not tell whether the maker's own page was changed.
                if (step == SetupStep.MAKER) TextButton(onClick = { onDone(step) }) { Text("I Did This") }
                if (step == SetupStep.PROOF) TextButton(enabled = !busy, onClick = { onDone(step) }) { Text("Skip") }
                if (plan.open.size > 1) {
                    TextButton(onClick = { showsAll = !showsAll }) { Text(if (showsAll) "Hide the rest" else "What is left") }
                }
            }
            if (showsAll) plan.open.drop(1).forEach { Text("• ${it.title}", style = MaterialTheme.typography.bodySmall) }
        }
        plan.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
