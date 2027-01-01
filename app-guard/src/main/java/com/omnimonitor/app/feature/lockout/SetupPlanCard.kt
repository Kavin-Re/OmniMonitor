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

internal fun setupTitle(plan: SetupPlan): String =
    if (plan.next == null) "Websites cannot be watched" else "Setup • ${plan.position} of ${plan.steps.size}"

/** The one card that leads through the setup. It shows one step at a time and goes away when nothing is left. */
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
    GroupedSection(title = setupTitle(plan), modifier = modifier) { SetupPlanContent(plan, busy, problem, onStep, onDone) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SetupPlanContent(
    plan: SetupPlan, busy: Boolean, problem: String?, onStep: (SetupStep) -> Unit, onDone: (SetupStep) -> Unit
) {
    var showsAll by remember { mutableStateOf(false) }
    plan.next?.let { step ->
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
                TextButton(onClick = { showsAll = !showsAll }) { Text(if (showsAll) "Hide the Rest" else "What Is Left") }
            }
        }
        if (showsAll) plan.open.drop(1).forEach { Text("• ${it.title}", style = MaterialTheme.typography.bodySmall) }
    }
    plan.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
