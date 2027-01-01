package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity

/** The last commands for the paired phone and how far each one got. */
@Composable
fun CommandDeliveryList() {
    val context = LocalContext.current
    val commands by remember { AppDatabase.getInstance(context).meshDao().observeRecentCommands(4) }
        .collectAsState(initial = emptyList())
    if (commands.isEmpty()) return
    Column {
        Text("Delivery", fontWeight = FontWeight.Medium)
        commands.forEach { row ->
            Text(describeDelivery(row, System.currentTimeMillis(), showPhone = commands.map { it.targetPeerId }.distinct().size > 1), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Who the next command is for. With one child there is nothing to choose. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChildPicker(children: List<KnownChild>, selected: String?, onSelect: (String?) -> Unit) {
    if (children.size < 2) return
    Column {
        Text("Send to", fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = selected == null, onClick = { onSelect(null) }, label = { Text("All phones") })
            children.forEach { child ->
                FilterChip(
                    selected = selected == child.tag,
                    enabled = child.understandsTarget,
                    onClick = { onSelect(child.tag) },
                    label = { Text(child.label) }
                )
            }
        }
        children.filterNot { it.understandsTarget }.forEach {
            Text("${it.label}: ${FamilyCommands.UPDATE_FIRST}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

fun describeDelivery(row: MeshOutboxEntity, nowUtc: Long, showPhone: Boolean = true): String {
    val fields = row.payload.split('|')
    val minutes = fields.getOrNull(3)?.toIntOrNull() ?: 0
    val what = when (fields.getOrNull(1)) {
        "GRANT_PASS" -> "+$minutes min pass"
        "SET_BUDGET" -> "Daily limit $minutes min"
        "LOCK_NOW" -> "Lock now"
        "UNLOCK_ALL" -> "Unlock all"
        "START_GUEST_VISIT" -> "Guest visit $minutes min"
        "END_GUEST_VISIT" -> "End guest visit"
        "SET_HOLIDAY_GRACE" -> "Holiday time +$minutes min"
        else -> "Command"
    }
    val state = when {
        row.status == MeshOutboxEntity.APPLIED -> "applied"
        row.status == MeshOutboxEntity.SUPERSEDED -> "not needed, a newer command came first"
        row.status == MeshOutboxEntity.REFUSED -> "refused by the other phone"
        row.status == MeshOutboxEntity.DELIVERED -> "delivered"
        nowUtc >= row.expiresAtUtc -> "expired before it was delivered"
        row.relayed -> "sent to the relay"
        else -> "waiting for the other phone"
    }
    val phone = ChildPhone.of(row.targetPeerId).takeIf { it.tag.isNotEmpty() && showPhone }?.let { " (${it.label})" }.orEmpty()
    return "$what$phone: $state"
}
