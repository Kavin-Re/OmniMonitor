package com.omnimonitor.sentinel

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.core.content.FileProvider
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.resilience.EncryptedBackupEngine
import com.omnimonitor.app.feature.forensics.ForensicsScreen
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import com.omnimonitor.app.telemetry.forensics.DeepSleepSnapshot
import com.omnimonitor.app.telemetry.forensics.ElfAlignmentReport
import com.omnimonitor.app.telemetry.forensics.ExitReasonEntry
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
import java.io.FileInputStream
import java.io.FileOutputStream

class SentinelMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        SentinelScanWorker.schedule(applicationContext)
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SentinelHomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sensorMonitor = remember { SensorSurveillanceMonitor(context.applicationContext) }
    val sentinelDb = remember { SentinelDatabase.getInstance(context.applicationContext) }
    val eventDao = remember { sentinelDb.atisEventDao() }
    val baselineDao = remember { sentinelDb.baselineDao() }

    DisposableEffect(sensorMonitor) {
        sensorMonitor.start()
        onDispose { sensorMonitor.stop() }
    }

    val sensorEvents by sensorMonitor.events.collectAsState()
    val shizukuAttr by sensorMonitor.attribution.collectAsState()
    val firewallState by LocalFirewallVpnService.state.collectAsState()
    val monitorServiceRunning by SentinelMonitorService.isRunning.collectAsState()
    val liveGnss by SentinelMonitorService.latestGnssResult.collectAsState()
    val persistedEvents by eventDao.observeRecent(200).collectAsState(initial = emptyList())
    val permChanges by baselineDao.observeChanges(100).collectAsState(initial = emptyList())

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
    var exitReasons by remember { mutableStateOf<List<ExitReasonEntry>>(emptyList()) }
    var elfReport by remember { mutableStateOf<ElfAlignmentReport?>(null) }
    var isolatedAppsCount by remember { mutableIntStateOf(0) }
    var capStatus by remember { mutableStateOf(PermissionChecker.inspect(context)) }

    var historyQuery by remember { mutableStateOf("") }
    var appQuery by remember { mutableStateOf("") }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    var backupPass by remember { mutableStateOf("") }
    var selectedQuestion by remember { mutableStateOf<AtisQueryEngine.PresetQuestion?>(null) }
    var qaAnswer by remember { mutableStateOf<String?>(null) }

    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            context.startForegroundService(Intent(context, LocalFirewallVpnService::class.java))
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        capStatus = PermissionChecker.inspect(context)
    }

    // Persist newly observed in-app sensor events with real foreground & baseline correlation
    LaunchedEffect(sensorEvents.size) {
        val latest = sensorEvents.firstOrNull() ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val callActive = CallTappingDetector.scan(context).any { it.severity == SurveillanceSeverity.CRITICAL }
            val fgPkg = AtisContextCorrelator.resolveForegroundPackage(context, latest.timestampMs)
            val baseline = latest.attributedPackage?.let { baselineDao.getBaseline(it) }
            val deviation = AtisBaselineEngine.isSensorDeviation(baseline, latest.sensorType)
            val classified = AtisContextCorrelator.classifySensorEvent(
                event = latest,
                isCallActive = callActive,
                foregroundPackage = fgPkg,
                shizukuAvailable = shizukuAttr.shizukuAvailable,
                baselineDeviation = deviation
            )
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

    suspend fun runFullScan() = withContext(Dispatchers.IO) {
        val caps = PermissionChecker.inspect(context)
        val attr = sensorMonitor.refreshShizukuAttribution()
        val calls = CallTappingDetector.scan(context)
        val audit = CausalityAndPersistenceAuditor.runAudit(context, sensorMonitor.events.value)
        val rf = RfAndGnssIntegrityMonitor.inspectCellAndDowngrade(context)
        val ka = RfAndGnssIntegrityMonitor.checkHardwareKeyAttestation()
        val sysInt = SystemIntegrityInspector.inspect(context)
        val guide = SystemIntegrityInspector.buildHardeningChecklist(sysInt)
        val apps = AppIdentityInspector.inspectInstalledApps(context, includeSystemApps = false)
        AtisBaselineEngine.syncBaselines(baselineDao, apps)
        val priv = PrivacyAuditor(context).auditInstalledApps()
        val ds = ForensicsTools.computeDeepSleep()
        val exits = ForensicsTools.readExitReasons(context)
        val elf = ForensicsTools.scanOwnApk16KbAlignment(context)
        val isoCount = priv.count { it.isolatedServiceCount > 0 }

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
            capStatus = caps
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
            exitReasons = exits
            elfReport = elf
            isolatedAppsCount = isoCount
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
        (if (rfResult?.severity == SurveillanceSeverity.CRITICAL) 1 else 0) +
        (if (liveGnss?.severity == SurveillanceSeverity.CRITICAL) 1 else 0)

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
                                subtitle = "User CAs: ${auditReport?.risks?.count { it.category == "USER_CA_CERT" } ?: 0} • Changes: ${permChanges.size} • RF: ${rfResult?.networkGeneration ?: "..."}",
                                pillText = if (unexplainedCount == 0) "Partial Visibility" else "Review Evidence",
                                pillTone = postureTone
                            )
                        }
                        item {
                            GroupedSection(title = "Background ATIS Monitor & Visibility") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Continuous Background Monitor", fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "Observes camera, mic, calls & GNSS even when app is closed",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = monitorServiceRunning,
                                        onCheckedChange = { enable ->
                                            val svc = Intent(context, SentinelMonitorService::class.java)
                                            if (enable) {
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                    context.startForegroundService(svc)
                                                } else context.startService(svc)
                                            } else {
                                                context.startService(svc.apply { action = SentinelMonitorService.ACTION_STOP })
                                            }
                                        }
                                    )
                                }
                                if (!capStatus.hasUsageStats || !capStatus.hasLocation || !capStatus.hasPhoneState) {
                                    Spacer(Modifier.height(6.dp))
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!capStatus.hasLocation || !capStatus.hasPhoneState) {
                                            OutlinedButton(onClick = {
                                                val reqs = mutableListOf(
                                                    Manifest.permission.READ_PHONE_STATE,
                                                    Manifest.permission.ACCESS_FINE_LOCATION
                                                )
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                    reqs += Manifest.permission.POST_NOTIFICATIONS
                                                }
                                                permLauncher.launch(reqs.toTypedArray())
                                            }) { Text("Grant Phone & Location") }
                                        }
                                        if (!capStatus.hasUsageStats) {
                                            OutlinedButton(onClick = {
                                                SystemIntegrityInspector.openSettingsSafely(context, Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                            }) { Text("Grant Usage Access") }
                                        }
                                    }
                                }
                            }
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
                            GroupedSection(title = "ATIS Security Intelligence Q&A (Local Evidence)") {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AtisQueryEngine.PresetQuestion.entries.forEach { q ->
                                        FilterChip(
                                            selected = selectedQuestion == q,
                                            onClick = {
                                                selectedQuestion = q
                                                qaAnswer = AtisQueryEngine.answer(q, persistedEvents, permChanges, appIdentities)
                                            },
                                            label = { Text(q.prompt) }
                                        )
                                    }
                                }
                                qaAnswer?.let { ans ->
                                    Spacer(Modifier.height(8.dp))
                                    Text(ans, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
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
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                val matching = if (historyQuery.isBlank()) persistedEvents else eventDao.search(historyQuery.trim())
                                                val devLabel = "${Build.MANUFACTURER} ${Build.MODEL}"
                                                val exported = EvidenceReportExporter.exportMarkdown(devLabel, matching)
                                                val outFile = File(context.filesDir, "atis_evidence_${System.currentTimeMillis()}.md")
                                                outFile.writeText(exported.markdown)
                                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                                                withContext(Dispatchers.Main) {
                                                    exportStatus = "Saved ${outFile.name} • SHA-256: ${exported.sha256Hex.take(16)}..."
                                                    val share = Intent(Intent.ACTION_SEND).apply {
                                                        type = "text/markdown"
                                                        putExtra(Intent.EXTRA_STREAM, uri)
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    runCatching { context.startActivity(Intent.createChooser(share, "Share ATIS Evidence Report")) }
                                                }
                                            }
                                        }
                                    ) { Text("Export & Share SHA-256 Report") }
                                }
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = backupPass,
                                    onValueChange = { backupPass = it },
                                    label = { Text("Optional passphrase for encrypted DB backup (.ombk)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedButton(
                                    onClick = {
                                        if (backupPass.length < 6) {
                                            exportStatus = "Enter at least 6 characters for backup passphrase."
                                            return@OutlinedButton
                                        }
                                        scope.launch(Dispatchers.IO) {
                                            sentinelDb.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                                            val dbFile = context.getDatabasePath("omnisentinel_atis.db")
                                            val outFile = File(context.filesDir, "atis_backup_${System.currentTimeMillis()}.ombk")
                                            FileInputStream(dbFile).use { inp ->
                                                FileOutputStream(outFile).use { out ->
                                                    EncryptedBackupEngine.encryptChunked(inp, out, backupPass.toCharArray())
                                                }
                                            }
                                            withContext(Dispatchers.Main) {
                                                exportStatus = "Encrypted DB backup saved: ${outFile.name}"
                                            }
                                        }
                                    }
                                ) { Text("Save Encrypted ATIS Backup (.ombk)") }
                                exportStatus?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        if (permChanges.isNotEmpty()) {
                            item {
                                GroupedSection(title = "Baseline Changes (${permChanges.size})") {
                                    permChanges.take(15).forEach { ch ->
                                        Text("[${ch.changeType}] ${ch.packageName}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium)
                                        Text(ch.detail, style = MaterialTheme.typography.bodySmall)
                                    }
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
                            GroupedSection(title = "RF & Live GNSS Integrity") {
                                rfResult?.let { rf ->
                                    KeyValueRow("Network Generation", rf.networkGeneration)
                                    KeyValueRow("2G Downgrade Alert", if (rf.downgradedTo2G) "DETECTED" else "None")
                                    KeyValueRow("CellIdentity Jump", if (rf.cellIdentityJump) "DETECTED" else "None")
                                    Text(rf.cellSummary, style = MaterialTheme.typography.bodySmall)
                                }
                                liveGnss?.let { g ->
                                    Spacer(Modifier.height(6.dp))
                                    KeyValueRow("Live GNSS Probe", g.summary)
                                }
                            }
                        }
                        item {
                            GroupedSection(title = "Network Metadata (Local VPN Log: ${firewallState.recentLogs.size})") {
                                if (firewallState.recentLogs.isEmpty()) {
                                    Text(
                                        if (firewallState.isActive) "Waiting for DNS/packet events..." else "Enable the Local DNS Sinkhole on Status tab to log DNS/connection metadata.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                } else {
                                    firewallState.recentLogs.take(15).forEach { log ->
                                        Text(
                                            "${log.protocol} ${log.destIp}:${log.destPort}" +
                                                (log.dnsQuery?.let { " • $it" } ?: "") +
                                                if (log.isTrackerMatch) " [TRACKER]" else "",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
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
                            ForensicsScreen(
                                cameraStatus = shizukuAttr.cameraClients.firstOrNull() ?: "Monitoring",
                                micStatus = shizukuAttr.audioClients.firstOrNull() ?: "Monitoring",
                                deepSleep = deepSleep,
                                exitReasons = exitReasons,
                                elfReport = elfReport,
                                isolatedAppsCount = isolatedAppsCount
                            )
                        }
                    }
                }
            }
        }
    }
}
