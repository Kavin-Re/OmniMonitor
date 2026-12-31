package com.omnimonitor.app.feature.hotspot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.monitoring.HotspotSnapshot
import com.omnimonitor.app.ui.components.KeyValueRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HotspotScreen(
    snapshot: HotspotSnapshot,
    sessions: List<HotspotSessionEntity>
) {
    val fmt = remember { SimpleDateFormat("MMM dd HH:mm", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Hotspot State vs. Tethering Accounting",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow(
                        "AP State",
                        when (snapshot.isApEnabled) {
                            true -> "Active"
                            false -> "Inactive"
                            null -> "Unavailable (OEM restricted)"
                        }
                    )
                    KeyValueRow("State Source", snapshot.apDetectionSource)
                    KeyValueRow(
                        "24h Tethering Traffic",
                        if (snapshot.tetheringAvailable && snapshot.tetheringBytes24h != null) {
                            FormatUtils.formatBytes(snapshot.tetheringBytes24h)
                        } else {
                            "Unavailable / Restricted"
                        }
                    )
                }
            }
        }

        item {
            Text(
                text = "Recorded Hotspot Sessions (${sessions.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }

        items(sessions) { session ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(session.stateLabel, fmt.format(Date(session.startTimestampUtc)))
                    KeyValueRow("Source", "${session.detectionSource} (${(session.confidence * 100).toInt()}%)")
                    session.tetheringBytesDelta?.let { bytes ->
                        KeyValueRow(if (session.stateLabel == HotspotSessionEntity.ENDED) "Data used" else "24h total at that time", FormatUtils.formatBytes(bytes))
                    }
                }
            }
        }
    }
}
