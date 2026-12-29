package com.omnimonitor.app.feature.forensics

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.telemetry.forensics.DeepSleepSnapshot
import com.omnimonitor.app.telemetry.forensics.ElfAlignmentReport
import com.omnimonitor.app.telemetry.forensics.ExitReasonEntry
import com.omnimonitor.app.telemetry.forensics.ForensicsTools
import com.omnimonitor.app.ui.components.KeyValueRow
import java.util.Locale

@Composable
fun ForensicsScreen(
    cameraStatus: String,
    micStatus: String,
    deepSleep: DeepSleepSnapshot,
    exitReasons: List<ExitReasonEntry>,
    elfReport: ElfAlignmentReport?,
    isolatedAppsCount: Int
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ForensicsLabSections(
                cameraStatus = cameraStatus,
                micStatus = micStatus,
                deepSleep = deepSleep,
                exitReasons = exitReasons,
                elfReport = elfReport,
                isolatedAppsCount = isolatedAppsCount
            )
        }
    }
}

@Composable
fun ForensicsLabSections(
    cameraStatus: String,
    micStatus: String,
    deepSleep: DeepSleepSnapshot,
    exitReasons: List<ExitReasonEntry>,
    elfReport: ElfAlignmentReport?,
    isolatedAppsCount: Int
) {
    val context = LocalContext.current
    var urlInput by remember { mutableStateOf("https://example.com/page?utm_source=x&fbclid=123&id=42") }
    var cleanedUrl by remember { mutableStateOf("") }
    var exifStatus by remember { mutableStateOf<String?>(null) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val out = ForensicsTools.stripExifFromUri(context, uri)
            exifStatus = if (out != null) "Stripped EXIF → ${out.name} (${out.length()} B)" else "Failed to strip EXIF"
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Live Hardware & Power Forensics", fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(6.dp))
                KeyValueRow("Camera Observer", cameraStatus)
                KeyValueRow("Mic Observer", micStatus)
                KeyValueRow("Uptime (Awake)", FormatUtils.formatDuration(deepSleep.uptimeMs))
                KeyValueRow(
                    "Deep Sleep",
                    "${FormatUtils.formatDuration(deepSleep.deepSleepMs)} (${String.format(Locale.US, "%.1f%%", deepSleep.deepSleepPercent)})"
                )
                KeyValueRow("Apps w/ isolatedProcess", isolatedAppsCount.toString())
                elfReport?.let { elf ->
                    KeyValueRow("APK 16KB ELF Align", "${elf.aligned16KbCount} / ${elf.totalNativeLibs} arm64 .so")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Privacy Hygiene Tools", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("URL with Trackers") },
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = { cleanedUrl = ForensicsTools.stripTrackingParams(urlInput) }) {
                    Text("Strip URL Trackers")
                }
                if (cleanedUrl.isNotEmpty()) {
                    Text(cleanedUrl, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
                Button(onClick = { imagePicker.launch("image/jpeg") }) {
                    Text("Strip JPEG EXIF / GPS")
                }
                exifStatus?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Text("ApplicationExitInfo History (${exitReasons.size})", fontWeight = FontWeight.SemiBold)
        exitReasons.forEach { entry ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(entry.processName, entry.reason)
                    Text("PSS ${entry.pssKb} KB • Importance ${entry.importance}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
