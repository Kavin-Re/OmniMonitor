package com.omnimonitor.app.feature.forensics

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.runtime.rememberCoroutineScope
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
    val scope = rememberCoroutineScope()
    var urlInput by remember { mutableStateOf("") }
    var cleanedUrl by remember { mutableStateOf("") }
    var exifStatus by remember { mutableStateOf<String?>(null) }
    var strippedFile by remember { mutableStateOf<File?>(null) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            exifStatus = "Stripping EXIF..."
            scope.launch {
                val out = withContext(Dispatchers.IO) { runCatching { ForensicsTools.stripPhoto(context, uri) } }
                strippedFile = out.getOrNull()
                exifStatus = out.fold({ "Clean copy ready: ${it.name} (${it.length()} B)" }, { "Not cleaned. ${it.message}" })
            }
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
                KeyValueRow("Sandboxed services", "$isolatedAppsCount apps")
                elfReport?.let { elf ->
                    KeyValueRow("16KB memory-page ready", "${elf.aligned16KbCount} / ${elf.totalNativeLibs} libraries")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Privacy Hygiene Tools", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("Link to clean") },
                    placeholder = { Text("Paste a URL to remove tracking tags (utm, fbclid, si...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = { cleanedUrl = ForensicsTools.stripTrackingParams(urlInput) },
                    enabled = urlInput.isNotBlank()
                ) {
                    Text("Strip Tracking Tags")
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
                strippedFile?.let { outFile ->
                    Button(
                        onClick = {
                            runCatching {
                                val shareUri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    outFile
                                )
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/jpeg"
                                    putExtra(Intent.EXTRA_STREAM, shareUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(share, "Share Clean Image"))
                            }.onFailure { exifStatus = "Sharing failed: ${it.message}" }
                        }
                    ) {
                        Text("Share / Save Clean Image")
                    }
                }
            }
        }

        Text("Recent App Exits (${exitReasons.size})", fontWeight = FontWeight.SemiBold)
        exitReasons.forEach { entry ->
            val humanReason = when (entry.reason) {
                "CRASH" -> "App crashed"
                "NATIVE_CRASH" -> "Native crash"
                "ANR" -> "Froze (ANR)"
                "LMK" -> "Closed for low memory"
                "EXIT_SELF" -> "Closed itself"
                "USER_STOP" -> "Stopped by user"
                "SIGNALED" -> "Stopped by OS signal"
                else -> "System exit (${entry.reason})"
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    KeyValueRow(entry.processName, humanReason)
                    Text("Memory: ${entry.pssKb / 1024} MB", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
