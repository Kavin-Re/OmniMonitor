package com.omnimonitor.app.feature.lockout

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone

/** One thing that waits for the parent. */
internal class AttentionItem(val title: String, val content: @Composable ColumnScope.() -> Unit)

/**
 * Everything that waits for the parent, in one place instead of a banner each. Only the most important one is open. The
 * others are one tap away.
 */
@Composable
internal fun AttentionStrip(items: List<AttentionItem>, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    var showsAll by rememberSaveable { mutableStateOf(false) }
    val expanded = showsAll && items.size > 1
    Surface(
        modifier = modifier.fillMaxWidth().animateContentSize(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            StatusPill(
                text = if (items.size == 1) "Needs Attention" else "Needs Attention • ${items.size}", tone = StatusTone.WARNING
            )
            (if (expanded) items else items.take(1)).forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                item.content(this)
            }
            if (items.size > 1) {
                TextButton(onClick = { showsAll = !showsAll }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (expanded) "Show Less" else "Show ${items.size - 1} More")
                }
            }
        }
    }
}

/** The actions a parent needs most, at the bottom of the screen where the thumb is. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickActionsBar(
    today: TimeToday?,
    offersParentMode: Boolean,
    onAdd: (Int) -> Unit,
    onChooseTime: () -> Unit,
    onPause: (Boolean) -> Unit,
    onParentMode: (Boolean) -> Unit,
    onLimitsOn: () -> Unit
) {
    val status = today?.status
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (status == GuardStatus.Paused) {
                Text("Limits are off, so there is nothing to add time to.", style = MaterialTheme.typography.bodySmall)
                Button(onClick = onLimitsOn, modifier = Modifier.fillMaxWidth()) { Text("Turn Limits On") }
                return@Column
            }
            Text("Add Extra Time Today", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                today?.closedBy?.let { "It counts for today, but $it still keeps games closed. \"Choose Time\" has a Quick Pass." }
                    ?: "Only for today. Tomorrow's limit stays the same.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onAdd(15) }, modifier = Modifier.weight(1f), contentPadding = TIGHT) { ButtonText("+15m") }
                Button(onClick = { onAdd(30) }, modifier = Modifier.weight(1f), contentPadding = TIGHT) { ButtonText("+30m") }
                FilledTonalButton(onClick = onChooseTime, modifier = Modifier.weight(1.8f), contentPadding = TIGHT) {
                    ButtonText("Choose Time")
                }
            }
            val paused = status is GuardStatus.LockedByParent
            val parentMode = status is GuardStatus.ParentMode
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onPause(!paused) }, modifier = Modifier.weight(1f), contentPadding = TIGHT) {
                    ButtonText(if (paused) "Resume Games" else "Pause Games")
                }
                if (offersParentMode) {
                    OutlinedButton(onClick = { onParentMode(!parentMode) }, modifier = Modifier.weight(1f), contentPadding = TIGHT) {
                        ButtonText(if (parentMode) "End Parent Mode" else "Parent Mode")
                    }
                }
            }
        }
    }
}

private val TIGHT = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

@Composable
private fun ButtonText(text: String) = Text(text, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)

/** [onAdd] leads to the look at today's use first. The two ways to give time, next to each other, so that the difference is clear before anything is tapped. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChooseTimeDialog(closedBy: String?, onAdd: (Int) -> Unit, onPass: (Int) -> Unit, onDismiss: () -> Unit) {
    var isPass by rememberSaveable { mutableStateOf(closedBy != null) }
    var extra by rememberSaveable { mutableIntStateOf(15) }
    var pass by rememberSaveable { mutableIntStateOf(15) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Give Time") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoiceRow(
                    selected = !isPass, onSelect = { isPass = false }, title = "Add Extra Time Today",
                    detail = "Adds to today's limit. Tomorrow stays the same. Games still close for Night Quiet and breaks."
                )
                if (!isPass) MinuteChips(EXTRA_CHOICES, extra) { extra = it }
                ChoiceRow(
                    selected = isPass, onSelect = { isPass = true }, title = "Quick Pass",
                    detail = "Opens everything right now, even during Night Quiet or a break. Ends by itself, and its time is not counted."
                )
                if (isPass) MinuteChips(PASS_CHOICES, pass) { pass = it }
            }
        },
        confirmButton = {
            Button(onClick = { if (isPass) onPass(pass) else onAdd(extra) }) {
                Text(if (isPass) "Start ${minutesLabel(pass)} Pass" else "Continue")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private val EXTRA_CHOICES = listOf(5, 10, 15, 30, 45, 60, 120)
private val PASS_CHOICES = listOf(15, 30, 60, 120, ALL_DAY_MINUTES)

internal fun minutesLabel(minutes: Int): String = if (minutes < 60) "${minutes}m" else "${minutes / 60}h" +
    if (minutes % 60 == 0) "" else " ${minutes % 60}m"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MinuteChips(choices: List<Int>, selected: Int?, onSelect: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { minutes ->
            FilterChip(selected = minutes == selected, onClick = { onSelect(minutes) }, label = { Text(minutesLabel(minutes)) })
        }
    }
}

/** A round button with a title and what it means. The whole row can be tapped. */
@Composable
internal fun ChoiceRow(selected: Boolean, onSelect: () -> Unit, title: String, detail: String) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onSelect).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) { TitleAndNote(title, detail) }
    }
}

@Composable
internal fun TitleAndNote(title: String, note: String?) {
    Text(title, style = MaterialTheme.typography.bodyLarge)
    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** The label of a switch row. */
@Composable
internal fun RowScope.SwitchLabel(title: String, note: String? = null) {
    Column(Modifier.weight(1f).padding(end = 12.dp, top = 4.dp, bottom = 4.dp)) { TitleAndNote(title, note) }
}

/** Closed at first. For what most parents never need. */
@Composable
internal fun MoreSection(title: String, note: String, open: Boolean, onToggle: () -> Unit) {
    Surface(
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth().semantics { stateDescription = if (open) "Open" else "Closed" },
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { TitleAndNote(title, note) }
            Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
        }
    }
}

/** The answer to the last tap. Stays above the list, so it is seen wherever the list is scrolled to. */
@Composable
internal fun MessageBar(message: String, onClose: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            TextButton(onClick = onClose) { Text("OK") }
        }
    }
}
