package com.omnimonitor.sentinel

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.core.content.FileProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.feature.forensics.ForensicsLabSections
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import com.omnimonitor.app.telemetry.forensics.DeepSleepSnapshot
import com.omnimonitor.app.telemetry.forensics.ForensicsTools
import com.omnimonitor.app.telemetry.privacy.PrivacyAuditor
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.HeroMetricCard
import com.omnimonitor.app.ui.components.KeyValueRow
import com.omnimonitor.app.ui.components.SegmentedPillTabs
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SentinelMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = DataPlanPreferences(applicationContext)
        setContent {
            val settings by prefs.settings.collectAsState(initial = DataPlanSettings())
            OmniMonitorTheme(
                themeMode = settings.themeMode,
                useDynamicColor = settings.useDynamicColor
            ) {
                SentinelHomeScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SentinelHomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sensorMonitor = remember { SensorSurveillanceMonitor(context.applicationContext) }
    val sentinelDb = remember { SentinelDatabase.getInstance(context.applicationContext) }
    val eventDao = remember { sentinelDb.atisEventDao() }

    DisposableEffect(sensorMonitor) {
        sensorMonitor.start()
        onDispose { sensorMonitor.stop() }
    }

    val sensorEvents by sensorMonitor.events.collectAsState()
    val shizukuAttr by sensorMonitor.attribution.collectAsState()
    val firewallState by LocalFirewallVpnService.state.collectAsState()
    val persistedEvents by eventDao.observeRecent(200).collectAsState(initial = emptyList())

    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Status", "Live", "History", "Apps & RF", "Harden")

    var callFindings by remember { mutableStateOf<List<CallTappingFinding>>(emptyList()) }
    var auditReport by remember { mutableStateOf<PersistenceAuditReport?>(null) }
    var rfResult by remember { mutableStateOf<RfIntegrityResult?>(null) }
    var keyAttest by remember { mutableStateOf<KeyAttestationStatus?>(null) }
    var integritySnap by remember { mutableStateOf<SystemIntegritySnapshot?>(null) }
    var hardeningItems by remember { mutableStateOf<List<HardeningGuideItem>>(emptyList()) }
    var appIdentities by remember { mutableStateOf<List<AppIdentityRecord>>(emptyList()) }
    var privacySummary by remember { mutableStateOf("Tap Scan to audit permissions") }
    var deepSleep by remember { mutableStateOf(DeepSleepSnapshot(0L, 0L, 0L, 0f)) }

    var historyQuery by remember { mutableStateOf("") }
    var appQuery by remember { mutableStateOf("") }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    var pendingExportMarkdown by remember { mutableStateOf<String?>(null) }
    var pendingExportSha by remember { mutableStateOf<String?>(null) }
    var showClearHistoryDialog by remember { mutableStateOf(false) }

    val saveReportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        val md = pendingExportMarkdown
        val sha = pendingExportSha
        if (uri != null && md != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(md.toByteArray(Charsets.UTF_8))
                    }
                }.onSuccess {
                    withContext(Dispatchers.Main) {
                        exportStatus = "Saved to selected folder • SHA-256: ${sha?.take(16).orEmpty()}..."
                    }
                }.onFailure { e ->
                    withContext(Dispatchers.Main) {
                        exportStatus = "Save failed: ${e.message}"
                    }
                }
            }
        }
    }

    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            context.startForegroundService(Intent(context, LocalFirewallVpnService::class.java))
        }
    }

    // Persist every newly observed sensor event with ATIS classification & limitations
    LaunchedEffect(sensorMonitor) {
        sensorMonitor.newEvents.collect { latest ->
            val callActive = withContext(Dispatchers.IO) {
                CallTappingDetector.scan(context).any { it.severity == SurveillanceSeverity.CRITICAL }
            }
            val classified = AtisContextCorrelator.classifySensorEvent(
                event = latest,
                isCallActive = callActive,
                foregroundPackage = null,
                shizukuAvailable = shizukuAttr.shizukuAvailable
            )
            withContext(Dispatchers.IO) {
                eventDao.insert(
                    AtisEventEntity(
                        timestampMs = classified.timestampMs,
                        eventType = classified.eventType,
                        packageName = classified.packageName,
                        classification = classified.classification.label,
                        evidenceSource = classified.evidenceSource,
                        detail = classified.detail,
                        limitations = classified.limitations
                    )
                )
            }
        }
    }

    suspend fun runFullScan() = withContext(Dispatchers.IO) {
        val attr = sensorMonitor.refreshShizukuAttribution()
        val calls = CallTappingDetector.scan(context)
        val audit = CausalityAndPersistenceAuditor.runAudit(context, sensorMonitor.events.value)
        val rf = RfAndGnssIntegrityMonitor.inspectCellAndDowngrade(context)
        val ka = RfAndGnssIntegrityMonitor.checkHardwareKeyAttestation()
        val sysInt = SystemIntegrityInspector.inspect(context)
        val guide = SystemIntegrityInspector.buildHardeningChecklist(sysInt)
        val apps = AppIdentityInspector.inspectInstalledApps(context, includeSystemApps = false)
        val priv = PrivacyAuditor(context).auditInstalledApps()
        val ds = ForensicsTools.computeDeepSleep()

        calls.forEach { f ->
            val ev = AtisContextCorrelator.classifyCallFinding(f)
            eventDao.insert(
                AtisEventEntity(
                    timestampMs = ev.timestampMs,
                    eventType = ev.eventType,
                    packageName = ev.packageName,
                    classification = ev.classification.label,
                    evidenceSource = ev.evidenceSource,
                    detail = ev.detail,
                    limitations = ev.limitations
                )
            )
        }

        withContext(Dispatchers.Main) {
            callFindings = calls
            auditReport = audit
            rfResult = rf
            keyAttest = ka
            integritySnap = sysInt
            hardeningItems = guide
            appIdentities = apps
            val dangerousCount = priv.sumOf { it.dangerousPermissions.size }
            privacySummary = "$dangerousCount sensitive permission grants across ${priv.size} apps"
            deepSleep = ds
            @Suppress("UNUSED_VARIABLE")
            val ignored = attr
        }
    }

    LaunchedEffect(Unit) { runFullScan() }

    val classifiedLive = remember(sensorEvents, callFindings, shizukuAttr) {
        val isCallActive = callFindings.any { it.severity == SurveillanceSeverity.CRITICAL }
        sensorEvents.map { ev ->
            AtisContextCorrelator.classifySensorEvent(
                event = ev,
                isCallActive = isCallActive,
                foregroundPackage = null,
                shizukuAvailable = shizukuAttr.shizukuAvailable
            )
        }
    }

    val unexplainedCount = classifiedLive.count { it.classification == AtisClassification.UNEXPLAINED } +
        callFindings.count { it.severity == SurveillanceSeverity.CRITICAL } +
        (auditReport?.risks?.count { it.severity == SurveillanceSeverity.CRITICAL } ?: 0) +
        (if (rfResult?.severity == SurveillanceSeverity.CRITICAL) 1 else 0)

    val postureTone = when {
        unexplainedCount > 0 -> StatusTone.CRITICAL
        (auditReport?.risks?.any { it.severity == SurveillanceSeverity.WARNING } == true) -> StatusTone.WARNING
        else -> StatusTone.INFO
    }

    Scaffold(
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("ATIS • OmniSentinel", fontWeight = FontWeight.Bold)
                        Text(
                            "Know what your phone reports • Verify what doesn't make sense",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    OutlinedButton(
                        onClick = { scope.launch { runFullScan() } },
                        modifier = Modifier.padding(end = 8.dp)
                    ) { Text("Scan") }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            SegmentedPillTabs(
                tabs = tabs,
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (selectedTab) {
                    0 -> {
                        item {
                            HeroMetricCard(
                                title = "ATIS EVIDENCE SUMMARY",
                                value = if (unexplainedCount == 0) "No Unexplained Alerts" else "$unexplainedCount Needs Review",
                                subtitle = "User CAs: ${auditReport?.risks?.count { it.category == "USER_CA_CERT" } ?: 0} • Call checks: ${callFindings.size} • RF: ${rfResult?.networkGeneration ?: "..."}",
                                pillText = if (unexplainedCount == 0) "Partial Visibility" else "Review Evidence",
                                pillTone = postureTone
                            )
                        }
                        item {
                            GroupedSection(title = "What Android Cannot Verify (Honest Limits)") {
                                AtisContextCorrelator.ANDROID_LIMITATIONS.forEach { lim ->
                                    Text("• $lim", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        item {
                            GroupedSection(title = "Accessible Platform & Hardware Indicators") {
                                integritySnap?.let { s ->
                                    KeyValueRow("Device", "${s.manufacturer} ${s.model}")
                                    KeyValueRow("OS / Patch", "${s.androidVersion} • ${s.securityPatch}")
                                    KeyValueRow("Verified Boot", s.verifiedBootState)
                                    KeyValueRow("USB Debugging", if (s.usbDebuggingEnabled) "Enabled" else "Off")
                                }
                                KeyValueRow("KeyAttestation", keyAttest?.detail ?: "Checking...")
                                KeyValueRow("Permissions Audit", privacySummary)
                                KeyValueRow(
                                    "Shizuku Attribution",
                                    if (shizukuAttr.shizukuAvailable) "Connected (dumpsys enabled)" else "Unavailable (callback-only)"
                                )
                            }
                        }
                        item {
                            GroupedSection(title = "Local DNS Metadata & Filter") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Tracker & Spyware DNS Sinkhole (1 VPN slot)")
                                    Switch(
                                        checked = firewallState.isActive,
                                        onCheckedChange = { enable ->
                                            if (enable) {
                                                val prep = VpnService.prepare(context)
                                                if (prep != null) vpnLauncher.launch(prep)
                                                else context.startForegroundService(Intent(context, LocalFirewallVpnService::class.java))
                                            } else {
                                                context.startService(
                                                    Intent(context, LocalFirewallVpnService::class.java).apply {
                                                        action = LocalFirewallVpnService.ACTION_STOP
                                                    }
                                                )
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    1 -> {
                        item {
                            GroupedSection(title = "Call-Tapping & Accessibility Context") {
                                if (callFindings.isEmpty()) {
                                    Text("No call-tapping or non-system Accessibility captures observed in current state.")
                                } else {
                                    callFindings.forEach { f ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(f.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                            StatusPill(f.severity.name, if (f.severity == SurveillanceSeverity.CRITICAL) StatusTone.CRITICAL else StatusTone.INFO)
                                        }
                                        Text(f.detail, style = MaterialTheme.typography.bodySmall)
                                        Spacer(Modifier.height(6.dp))
                                    }
                                }
                            }
                        }
                        items(classifiedLive) { item ->
                            val tone = when (item.classification) {
                                AtisClassification.EXPECTED_CONSISTENT -> StatusTone.GOOD
                                AtisClassification.UNUSUAL -> StatusTone.WARNING
                                AtisClassification.UNEXPLAINED -> StatusTone.CRITICAL
                                AtisClassification.INSUFFICIENT_EVIDENCE -> StatusTone.MUTED
                            }
                            GroupedSection(title = "${item.eventType} • ${item.classification.label}") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(item.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                    StatusPill(item.classification.name, tone)
                                }
                                Text("Source: ${item.evidenceSource}", style = MaterialTheme.typography.labelSmall)
                                Text("Limits: ${item.limitations}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }

                    2 -> {
                        item {
                            GroupedSection(title = "Searchable Event History & Evidence Export") {
                                OutlinedTextField(
                                    value = historyQuery,
                                    onValueChange = { historyQuery = it },
                                    label = { Text("Filter history (package, type, classification)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                val matching = if (historyQuery.isBlank()) persistedEvents else eventDao.search(historyQuery.trim())
                                                val devLabel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
                                                val exported = EvidenceReportExporter.exportMarkdown(devLabel, matching)
                                                withContext(Dispatchers.Main) {
                                                    pendingExportMarkdown = exported.markdown
                                                    pendingExportSha = exported.sha256Hex
                                                    saveReportLauncher.launch("atis_evidence_${System.currentTimeMillis()}.md")
                                                }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Save Report (.md)")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                val matching = if (historyQuery.isBlank()) persistedEvents else eventDao.search(historyQuery.trim())
                                                val devLabel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
                                                val exported = EvidenceReportExporter.exportMarkdown(devLabel, matching)
                                                val dir = File(context.filesDir, "atis_reports").apply { mkdirs() }
                                                val outFile = File(dir, "atis_evidence_${System.currentTimeMillis()}.md")
                                                outFile.writeText(exported.markdown)
                                                val uri = FileProvider.getUriForFile(
                                                    context,
                                                    "${context.packageName}.fileprovider",
                                                    outFile
                                                )
                                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/markdown"
                                                    putExtra(Intent.EXTRA_STREAM, uri)
                                                    putExtra(Intent.EXTRA_SUBJECT, "ATIS Evidence Report (SHA-256: ${exported.sha256Hex.take(16)})")
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                }
                                                withContext(Dispatchers.Main) {
                                                    exportStatus = "Ready to share • SHA-256: ${exported.sha256Hex.take(16)}..."
                                                    context.startActivity(Intent.createChooser(shareIntent, "Share ATIS Evidence Report"))
                                                }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Share Report")
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                OutlinedButton(
                                    onClick = { showClearHistoryDialog = true },
                                    enabled = persistedEvents.isNotEmpty(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Clear Event History (${persistedEvents.size})")
                                }
                                exportStatus?.let {
                                    Spacer(Modifier.height(4.dp))
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        val filteredHistory = persistedEvents.filter { ev ->
                            historyQuery.isBlank() ||
                                ev.detail.contains(historyQuery, ignoreCase = true) ||
                                (ev.packageName?.contains(historyQuery, ignoreCase = true) == true) ||
                                ev.classification.contains(historyQuery, ignoreCase = true)
                        }
                        items(filteredHistory, key = { it.id }) { ev ->
                            GroupedSection(title = "${ev.eventType} • ${ev.classification}") {
                                Text(ev.detail, style = MaterialTheme.typography.bodySmall)
                                Text("Source: ${ev.evidenceSource} • Pkg: ${ev.packageName ?: "unattributed"}", style = MaterialTheme.typography.labelSmall)
                                Text("Limits: ${ev.limitations}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }

                    3 -> {
                        item {
                            GroupedSection(title = "RF & GNSS Integrity") {
                                rfResult?.let { rf ->
                                    KeyValueRow("Network Generation", rf.networkGeneration)
                                    KeyValueRow("2G Downgrade Alert", if (rf.downgradedTo2G) "DETECTED" else "None")
                                    KeyValueRow("CellIdentity Jump", if (rf.cellIdentityJump) "DETECTED" else "None")
                                    Text(rf.cellSummary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        item {
                            GroupedSection(title = "App Identity Verification (${appIdentities.size} user apps)") {
                                Text(
                                    "Note: A valid signature or familiar package identity is useful evidence, not proof that an app is harmless.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = appQuery,
                                    onValueChange = { appQuery = it },
                                    label = { Text("Search package, label, or installer") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        val filteredApps = appIdentities.filter { a ->
                            appQuery.isBlank() ||
                                a.packageName.contains(appQuery, ignoreCase = true) ||
                                a.appLabel.contains(appQuery, ignoreCase = true) ||
                                (a.installerPackage?.contains(appQuery, ignoreCase = true) == true)
                        }
                        items(filteredApps.take(40), key = { it.packageName }) { app ->
                            GroupedSection(title = "${app.appLabel} (v${app.versionName})") {
                                KeyValueRow("Package", app.packageName)
                                KeyValueRow("Installer", app.installerPackage ?: "Unknown / Sideloaded")
                                KeyValueRow("Signer SHA-256", app.signingCertSha256?.take(23) ?: "Unavailable")
                                if (app.grantedSensitivePermissions.isNotEmpty()) {
                                    Text("Sensitive: ${app.grantedSensitivePermissions.joinToString()}", style = MaterialTheme.typography.bodySmall)
                                }
                                if (app.specialAccessGrants.isNotEmpty()) {
                                    Text("Special Access: ${app.specialAccessGrants.joinToString()}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }

                    else -> {
                        item {
                            GroupedSection(title = "Samsung / Android Hardening Guide") {
                                hardeningItems.forEach { item ->
                                    Text(item.title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                    Text(item.guidance, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    OutlinedButton(
                                        onClick = { SystemIntegrityInspector.openSettingsSafely(context, item.settingsAction) }
                                    ) {
                                        Text("Open Settings")
                                    }
                                    Spacer(Modifier.height(6.dp))
                                }
                            }
                        }
                        item {
                            GroupedSection(title = "Persistence Vectors (${auditReport?.risks?.size ?: 0})") {
                                val risks = auditReport?.risks.orEmpty()
                                if (risks.isEmpty()) {
                                    Text("No persistence risks flagged in accessible APIs.")
                                } else {
                                    risks.take(25).forEach { r ->
                                        Text("[${r.severity}] ${r.category}: ${r.subject}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                        Text(r.detail, style = MaterialTheme.typography.bodySmall)
                                        Spacer(Modifier.height(4.dp))
                                    }
                                }
                            }
                        }
                        item {
                            ForensicsLabSections(
                                cameraStatus = shizukuAttr.cameraClients.firstOrNull() ?: "Monitoring",
                                micStatus = shizukuAttr.audioClients.firstOrNull() ?: "Monitoring",
                                deepSleep = deepSleep,
                                exitReasons = emptyList(),
                                elfReport = null,
                                isolatedAppsCount = 0
                            )
                        }
                    }
                }
            }
        }
        if (showClearHistoryDialog) {
            AlertDialog(
                onDismissRequest = { showClearHistoryDialog = false },
                title = { Text("Clear saved ATIS history?") },
                text = { Text("This deletes all ${persistedEvents.size} saved sensor and call-check events from this phone. Export a report first if you want to keep a copy.") },
                confirmButton = {
                    Button(
                        onClick = {
                            showClearHistoryDialog = false
                            scope.launch(Dispatchers.IO) {
                                eventDao.clearAll()
                                withContext(Dispatchers.Main) {
                                    exportStatus = "Saved history cleared."
                                }
                            }
                        }
                    ) { Text("Clear History") }
                },
                dismissButton = {
                    TextButton(onClick = { showClearHistoryDialog = false }) { Text("Cancel") }
                }
            )
        }
    }
}
