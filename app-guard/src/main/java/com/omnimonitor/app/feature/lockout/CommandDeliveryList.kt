package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
            Text(describeDelivery(row, System.currentTimeMillis()), style = MaterialTheme.typography.bodySmall)
        }
    }
}

fun describeDelivery(row: MeshOutboxEntity, nowUtc: Long): String {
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
        row.status == MeshOutboxEntity.REFUSED -> "refused by the other phone"
        row.status == MeshOutboxEntity.DELIVERED -> "delivered"
        nowUtc >= row.expiresAtUtc -> "expired before it was delivered"
        row.relayed -> "sent to the relay"
        else -> "waiting for the other phone"
    }
    return "$what: $state"
}
