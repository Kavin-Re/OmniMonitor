package com.omnimonitor.app.feature.dataplan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.ui.components.KeyValueRow

@Composable
fun DataPlanScreen(
    settings: DataPlanSettings,
    mobileUsedBytes: Long,
    wifiUsedBytes: Long,
    onSavePlan: (Long, Long, Int, Boolean, Boolean) -> Unit
) {
    var mobileMbText by remember(settings.mobileQuotaMb) { mutableStateOf(settings.mobileQuotaMb.toString()) }
    var wifiMbText by remember(settings.wifiQuotaMb) { mutableStateOf(settings.wifiQuotaMb.toString()) }
    var cycleDayText by remember(settings.billingCycleStartDay) { mutableStateOf(settings.billingCycleStartDay.toString()) }
    var warn80 by remember(settings.warnAt80Percent) { mutableStateOf(settings.warnAt80Percent) }
    var warn100 by remember(settings.warnAt100Percent) { mutableStateOf(settings.warnAt100Percent) }

    val mobileQuotaBytes = settings.mobileQuotaMb * 1024L * 1024L
    val mobileRatio = if (mobileQuotaBytes > 0) (mobileUsedBytes.toFloat() / mobileQuotaBytes.toFloat()).coerceIn(0f, 1f) else 0f
    val forecast = remember(mobileUsedBytes, settings.mobileQuotaMb) {
        DataPlanBurnRate.compute(mobileUsedBytes, settings.mobileQuotaMb)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Current Usage vs. Quota", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow("Mobile (24h)", "${FormatUtils.formatBytes(mobileUsedBytes)} / ${settings.mobileQuotaMb} MB")
                    LinearProgressIndicator(progress = { mobileRatio }, modifier = Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(8.dp))
                    KeyValueRow("Burn Rate", String.format(java.util.Locale.US, "%.0f MB/day", forecast.burnRateMbPerDay))
                    KeyValueRow("30-Day Projection", "${forecast.projected30DayMb} MB")
                    KeyValueRow("Est. Days on Quota", forecast.daysRemainingAtRate?.let { "$it days" } ?: "—")
                    KeyValueRow("Wi-Fi (24h)", "${FormatUtils.formatBytes(wifiUsedBytes)} / ${settings.wifiQuotaMb} MB")
                    KeyValueRow("Billing Cycle Reset Day", "Day ${settings.billingCycleStartDay}")
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Configure Data Plan", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = mobileMbText,
                        onValueChange = { mobileMbText = it.filter(Char::isDigit) },
                        label = { Text("Mobile Quota (MB)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = wifiMbText,
                        onValueChange = { wifiMbText = it.filter(Char::isDigit) },
                        label = { Text("Wi-Fi Quota (MB)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = cycleDayText,
                        onValueChange = { cycleDayText = it.filter(Char::isDigit) },
                        label = { Text("Billing Cycle Day (1-28)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Alert at 80% quota")
                        Switch(checked = warn80, onCheckedChange = { warn80 = it })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Alert at 100% quota")
                        Switch(checked = warn100, onCheckedChange = { warn100 = it })
                    }
                    Button(onClick = {
                        onSavePlan(
                            mobileMbText.toLongOrNull() ?: settings.mobileQuotaMb,
                            wifiMbText.toLongOrNull() ?: settings.wifiQuotaMb,
                            cycleDayText.toIntOrNull() ?: settings.billingCycleStartDay,
                            warn80,
                            warn100
                        )
                    }) {
                        Text("Save Data Plan")
                    }
                }
            }
        }
    }
}
