package com.omnimonitor.app.feature.dataplan

import com.omnimonitor.app.ui.components.AlertsOffNotice
import com.omnimonitor.app.ui.components.rememberAlertsAccess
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.KeyValueRow

@Composable
fun DataPlanScreen(
    settings: DataPlanSettings,
    mobileCycleBytes: Long,
    wifiCycleBytes: Long?,
    mobileBytes24h: Long,
    forecast: DataPlanForecast?,
    onSavePlan: (Long, Long, Int, Boolean, Boolean) -> Unit
) {
    var mobileMbText by remember(settings.mobileQuotaMb) { mutableStateOf(settings.mobileQuotaMb.toString()) }
    var wifiMbText by remember(settings.wifiQuotaMb) { mutableStateOf(settings.wifiQuotaMb.toString()) }
    var cycleDayText by remember(settings.billingCycleStartDay) { mutableStateOf(settings.billingCycleStartDay.toString()) }
    var warn80 by remember(settings.warnAt80Percent) { mutableStateOf(settings.warnAt80Percent) }
    var warn100 by remember(settings.warnAt100Percent) { mutableStateOf(settings.warnAt100Percent) }
    var savedFeedback by remember { mutableStateOf(false) }

    val usedShare = DataPlanBurnRate.usedShare(mobileCycleBytes, settings.mobileQuotaMb)
    val alerts = rememberAlertsAccess()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            GroupedSection(title = "Current Usage vs. Quota") {
                KeyValueRow("Mobile (this cycle)", "${FormatUtils.formatBytes(mobileCycleBytes)} / ${settings.mobileQuotaMb} MB")
                LinearProgressIndicator(progress = { usedShare.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(4.dp))
                KeyValueRow("Mobile (24h)", FormatUtils.formatBytes(mobileBytes24h))
                if (forecast == null) {
                    KeyValueRow("Forecast", "From the third day of the cycle on")
                } else {
                    KeyValueRow("Usual Day", FormatUtils.formatBytes(forecast.medianBytesPerDay))
                    KeyValueRow("By the End of the Cycle", "About ${FormatUtils.formatBytes(forecast.expectedBytes)}")
                    KeyValueRow("Likely Range", "${FormatUtils.formatBytes(forecast.lowBytes)} to ${FormatUtils.formatBytes(forecast.highBytes)}")
                    KeyValueRow("Plan Lasts", forecast.daysUntilEmpty?.let { "About $it more days" } ?: "Until the cycle ends")
                }
                KeyValueRow("Wi-Fi (this cycle)", "${wifiCycleBytes?.let { FormatUtils.formatBytes(it) } ?: "Not measured"} / ${settings.wifiQuotaMb} MB")
                KeyValueRow("Billing Cycle Reset Day", "Day ${settings.billingCycleStartDay}")
            }
        }

        item {
            GroupedSection(title = "Configure Data Plan") {
                OutlinedTextField(
                    value = mobileMbText,
                    onValueChange = { mobileMbText = it.filter(Char::isDigit).take(7); savedFeedback = false },
                    label = { Text("Mobile Quota (MB)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = wifiMbText,
                    onValueChange = { wifiMbText = it.filter(Char::isDigit).take(7); savedFeedback = false },
                    label = { Text("Wi-Fi Quota (MB)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = cycleDayText,
                    onValueChange = { cycleDayText = it.filter(Char::isDigit).take(2); savedFeedback = false },
                    label = { Text("Billing Cycle Day (1-28)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Alert at 80% quota")
                    Switch(checked = warn80, onCheckedChange = { warn80 = it; savedFeedback = false })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Alert at 100% quota")
                    Switch(checked = warn100, onCheckedChange = { warn100 = it; savedFeedback = false })
                }
                if (warn80 || warn100) AlertsOffNotice(alerts)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = {
                        onSavePlan(
                            mobileMbText.toLongOrNull() ?: settings.mobileQuotaMb,
                            wifiMbText.toLongOrNull() ?: settings.wifiQuotaMb,
                            (cycleDayText.toIntOrNull() ?: settings.billingCycleStartDay).coerceIn(1, 28),
                            warn80,
                            warn100
                        )
                        savedFeedback = true
                        if (warn80 || warn100) alerts.askIfNeeded()
                    }) {
                        Text("Save Data Plan")
                    }
                    if (savedFeedback) {
                        Text(
                            "Saved",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}
