package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal fun keyTag(fieldTag: String, digit: Int) = "${fieldTag}_key_$digit"

/**
 * Number keys of our own for a PIN. The phone's keyboard could cover the buttons below the field, remember what was typed
 * or belong to another app. The digits are in a new order every time, so the place of a finger does not give the PIN away.
 */
@Composable
internal fun ColumnScope.NumberKeypad(
    fieldTag: String,
    onDigit: (Int) -> Unit,
    onDelete: () -> Unit,
    onClear: () -> Unit,
    /** Takes the place of "Clear", for example to go on to the next field. */
    onNext: (() -> Unit)? = null
) {
    val digits = remember { (0..9).shuffled() }
    Column(
        Modifier.widthIn(max = 340.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        digits.take(9).chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { DigitKey(fieldTag, it, onDigit) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = onNext ?: onClear, modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = KEY_PADDING) {
                Text(if (onNext != null) "Next" else "Clear", maxLines = 1)
            }
            DigitKey(fieldTag, digits.last(), onDigit)
            TextButton(
                onClick = onDelete, contentPadding = KEY_PADDING,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Delete last digit" }
            ) { Text("⌫", style = MaterialTheme.typography.titleLarge) }
        }
    }
}

@Composable
private fun RowScope.DigitKey(fieldTag: String, digit: Int, onDigit: (Int) -> Unit) {
    FilledTonalButton(
        onClick = { onDigit(digit) },
        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag(keyTag(fieldTag, digit)),
        shape = MaterialTheme.shapes.medium,
        contentPadding = KEY_PADDING
    ) { Text(digit.toString(), style = MaterialTheme.typography.titleLarge) }
}

private val KEY_PADDING = PaddingValues(4.dp)
