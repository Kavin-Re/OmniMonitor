package com.omnimonitor.sentinel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.resilience.ProcessRestarter
import com.omnimonitor.app.feature.forensics.ForensicsLabSections
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import com.omnimonitor.app.telemetry.forensics.DeepSleepSnapshot
import com.omnimonitor.app.telemetry.forensics.ElfAlignmentReport
import com.omnimonitor.app.telemetry.forensics.ExitReasonEntry
import com.omnimonitor.app.telemetry.forensics.ForensicsTools
import com.omnimonitor.app.telemetry.privacy.PrivacyAuditor
import com.omnimonitor.app.ui.components.VpnSlotDialog
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.HeroMetricCard
import com.omnimonitor.app.ui.components.KeyValueRow
import com.omnimonitor.app.ui.components.ReleaseUpdateCard
import com.omnimonitor.app.ui.components.SegmentedPillTabs
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.components.rememberDocumentSaver
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SentinelMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        SentinelScanWorker.schedule(applicationContext)
        AppUpdateWorker.sync(applicationContext)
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

    val sink = remember { FindingSink.create(context) }
    val recorder = remember { SensorEventRecorder(context.applicationContext, sentinelDb, sink) }

    DisposableEffect(sensorMonitor) {
        sensorMonitor.start()
        onDispose { sensorMonitor.stop() }
    }

    val sensorEvents by sensorMonitor.events.collectAsState()
    val shizukuAttr by sensorMonitor.attribution.collectAsState()
    val firewallState by LocalFirewallVpnService.state.collectAsState()
    val monitorServiceRunning by SentinelMonitorService.isRunning.collectAsState()
    val liveGnss by SentinelMonitorService.latestGnssResult.collectAsState()
    val gpsState by SentinelMonitorService.gpsState.collectAsState()
    val findings by remember { sentinelDb.findingDao().observeUnresolved() }.collectAsState(initial = emptyList())
    val persistedEvents by eventDao.observeRecent(200).collectAsState(initial = emptyList())
    val permChanges by baselineDao.observeChanges(100).collectAsState(initial = emptyList())

    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Checkup", "Activity", "Apps & RF", "Harden")

    var callFindings by remember { mutableStateOf<List<CallTappingFinding>>(emptyList()) }
    var callContext by remember { mutableStateOf(CallContext(isActive = false)) }
    var failedChecks by remember { mutableStateOf<List<String>>(emptyList()) }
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

    var resumes by remember { mutableIntStateOf(0) }

    var historyQuery by remember { mutableStateOf("") }
    var activityFilter by remember { mutableStateOf("All") }
    var appQuery by remember { mutableStateOf("") }
    var appFilter by remember { mutableStateOf("All") }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    var backupPass by remember { mutableStateOf("") }
    var showVpnConflictDialog by remember { mutableStateOf(false) }
    var showClearHistoryDialog by remember { mutableStateOf(false) }
    var selectedQuestion by remember { mutableStateOf<AtisQueryEngine.PresetQuestion?>(null) }
    var qaAnswer by remember { mutableStateOf<String?>(null) }
    var isScanning by remember { mutableStateOf(false) }
    var lastScannedMs by remember { mutableStateOf<Long?>(null) }

    val saver = rememberDocumentSaver { exportStatus = it }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            exportStatus = "Working…"
            scope.launch { exportStatus = restoreBackup(context, uri, backupPass.toCharArray()) }
        }
    }

    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            LocalFirewallVpnService.setDnsSinkholeMode(context, true)
            context.startForegroundService(Intent(context, LocalFirewallVpnService::class.java))
        }
    }

    // While the background monitor runs, it stores these events.
    LaunchedEffect(sensorMonitor) {
        sensorMonitor.newEvents.collect { event ->
            if (SentinelMonitorService.isRunning.value) return@collect
            withContext(Dispatchers.IO) { recorder.record(event, sensorMonitor.attribution.value.shizukuAvailable) }
        }
    }
    LaunchedEffect(sensorMonitor) {
        sensorMonitor.ended.collect { use ->
            if (!SentinelMonitorService.isRunning.value) withContext(Dispatchers.IO) { recorder.ended(use) }
        }
    }

    suspend fun runFullScan(force: Boolean = false) {
        isScanning = true
        try {
            withContext(Dispatchers.IO) {
                val caps = PermissionChecker.inspect(context)
                sensorMonitor.refreshShizukuAttribution()
                val report = ScanRepository.get(context).runScan(sensorMonitor.events.value, force)
                val sysInt = SystemIntegrityInspector.inspect(context, report.tamperSignals.orEmpty())
                val guide = SystemIntegrityInspector.buildHardeningChecklist(sysInt)
                val isoCount = PrivacyAuditor(context).auditInstalledApps().count { it.isolatedServiceCount > 0 }
                val ds = ForensicsTools.computeDeepSleep()
                val exits = ForensicsTools.readExitReasons(context)
                val elf = ForensicsTools.scanOwnApk16KbAlignment(context)

                withContext(Dispatchers.Main) {
                    capStatus = caps
                    callFindings = report.calls?.findings.orEmpty()
                    callContext = report.calls?.call ?: CallContext(isActive = false)
                    auditReport = report.audit
                    rfResult = report.radio.maxByOrNull { it.severity }
                    keyAttest = report.boot
                    integritySnap = sysInt
                    hardeningItems = guide
                    appIdentities = report.apps
                    failedChecks = report.failedSteps
                    val userAppsWithSensitive = report.apps.count { it.grantedSensitivePermissions.isNotEmpty() || it.specialAccessGrants.isNotEmpty() }
                    privacySummary = "$userAppsWithSensitive of ${report.apps.size} user apps hold mic/cam/location"
                    deepSleep = ds
                    exitReasons = exits
                    elfReport = elf
                    isolatedAppsCount = isoCount
                    lastScannedMs = report.atMs
                }
            }
        } finally {
            isScanning = false
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                capStatus = PermissionChecker.inspect(context)
                resumes++
                SentinelMonitorService.onAppVisible(context)
                if (!isScanning) scope.launch { runFullScan() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        capStatus = PermissionChecker.inspect(context)
        SentinelMonitorService.onAppVisible(context)
        scope.launch { runFullScan(force = true) }
    }

    val setupSteps = remember(capStatus, monitorServiceRunning, resumes) { SetupStep.missing(context, monitorServiceRunning) }
    val alertsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        resumes++
        // Android asks only twice. After that, only its settings page helps.
        if (SentinelAlerts.canShow(context)) scope.launch { runFullScan(force = true) } else SetupStep.openAlertSettings(context)
    }

    fun runSetupStep(step: SetupStep) {
        when (step) {
            SetupStep.SENSORS -> permLauncher.launch(SENSOR_PERMISSIONS)
            SetupStep.ALERTS ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) alertsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                else SetupStep.openAlertSettings(context)
            SetupStep.USAGE -> SystemIntegrityInspector.openSettingsSafely(context, Settings.ACTION_USAGE_ACCESS_SETTINGS)
            SetupStep.WATCHDOG -> SentinelMonitorService.setEnabled(context, true)
            SetupStep.BATTERY -> runCatching { context.startActivity(SetupStep.batteryRequest(context)) }
            SetupStep.AUTOSTART -> SetupStep.openAutostart(context)
            SetupStep.BACKGROUND_LOCATION ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) permLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }
    }

    val classifiedLive = remember(sensorEvents, callContext, shizukuAttr) {
        sensorEvents.map { ev ->
            AtisContextCorrelator.classifySensorEvent(
                event = ev,
                call = callContext,
                foregroundPackage = ev.foregroundPackage,
                shizukuAvailable = shizukuAttr.shizukuAvailable
            )
        }
    }

    val openFindings = findings.filter { it.status == FindingStatus.OPEN.name }
    val unexplainedCount = openFindings.count { it.severity == SurveillanceSeverity.CRITICAL.name }
    val warningCount = openFindings.count { it.severity == SurveillanceSeverity.WARNING.name }

    val heroSummary = AtisHeroSummary.compute(
        unexplainedCount = unexplainedCount,
        warningCount = warningCount,
        hasUsageStats = capStatus.hasUsageStats,
        hasPhoneState = capStatus.hasPhoneState,
        hasLocation = capStatus.hasLocation,
        shizukuAvailable = shizukuAttr.shizukuAvailable
    )

    val postureTone = when {
        heroSummary.isAlert -> StatusTone.CRITICAL
        heroSummary.isSetupIncomplete || warningCount > 0 -> StatusTone.WARNING
        shizukuAttr.shizukuAvailable -> StatusTone.GOOD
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
                        onClick = { scope.launch { runFullScan(force = true) } },
                        enabled = !isScanning,
                        modifier = Modifier.padding(end = 8.dp)
                    ) { Text(if (isScanning) "Scanning..." else "Scan") }
                }
            )
        }
    ) { innerPadding ->
        val timeFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
        val isWideTablet = LocalConfiguration.current.screenWidthDp >= 600
        val tabIcons = listOf(
            Icons.Rounded.Shield,
            Icons.Rounded.Sensors,
            Icons.Rounded.Radar,
            Icons.Rounded.Security
        )
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (isWideTablet) {
                NavigationRail(windowInsets = WindowInsets(0)) {
                    tabs.forEachIndexed { idx, label ->
                        NavigationRailItem(
                            selected = selectedTab == idx,
                            onClick = { selectedTab = idx },
                            icon = { Icon(tabIcons[idx], contentDescription = label) },
                            label = { Text(label) }
                        )
                    }
                }
            }
            Column(modifier = Modifier.weight(1f).fillMaxSize()) {
                if (isScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (!isWideTablet) {
                    SegmentedPillTabs(
                        tabs = tabs,
                        selectedIndex = selectedTab,
                        onSelect = { selectedTab = it },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when (selectedTab) {
                        0 -> {
                            item {
                                val checkedLabel = lastScannedMs?.let { "Checked ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it))}" } ?: "Checking..."
                                HeroMetricCard(
                                    title = "ATIS PHONE CHECK",
                                    value = heroSummary.headline,
                                    subtitle = "$checkedLabel • Custom certs: ${auditReport?.risks?.count { it.category == "USER_CA_CERT" } ?: 0} • Cell: ${rfResult?.networkGeneration ?: "..."}",
                                    pillText = heroSummary.pillText,
                                    pillTone = postureTone
                                )
                            }
                            val heldBack = findings.count { it.alertDue }
                            if (heldBack > 0) {
                                item {
                                    Text(
                                        "$heldBack ${if (heldBack == 1) "finding" else "findings"} could not be shown as an alert. See the list below.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            if (setupSteps.isNotEmpty()) {
                                item { SetupSection(setupSteps, onStep = ::runSetupStep) }
                            }
                            if (failedChecks.isNotEmpty()) {
                                item {
                                    Text(
                                        "Not checked this time: ${failedChecks.joinToString()}. Tap Scan to try again.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            if (findings.isNotEmpty()) {
                                item {
                                    FindingsSection(
                                        findings = findings,
                                        timeFmt = timeFmt,
                                        onSeen = { id -> scope.launch(Dispatchers.IO) { sink.acknowledge(id) } },
                                        onExpected = { id -> scope.launch(Dispatchers.IO) { sink.markExpected(id) } }
                                    )
                                }
                            }
                            item {
                                val screenOffAlerts = openFindings.count { it.category == "MICROPHONE" || it.category == "CAMERA" }
                                val callAlerts = openFindings.count { it.category == "CALL_CONTEXT" }
                                val userCaCount = auditReport?.risks?.count { it.category == "USER_CA_CERT" } ?: 0
                                val appRiskCount = auditReport?.risks?.count { it.severity != SurveillanceSeverity.INFO } ?: 0
                                val tamperCount = integritySnap?.tamperSignals?.size ?: 0

                                GroupedSection(title = "Security Checkup (Tap a Row to Inspect)") {
                                    CheckupRow(
                                        title = "Mic & Camera",
                                        subtitle = if (screenOffAlerts > 0) "$screenOffAlerts unusual use(s)" else "No unusual use seen",
                                        pillText = if (screenOffAlerts > 0) "Check" else "Clear",
                                        tone = if (screenOffAlerts > 0) StatusTone.CRITICAL else StatusTone.GOOD,
                                        icon = if (screenOffAlerts > 0) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                                        onClick = { selectedTab = 1 }
                                    )
                                    val capturing = shizukuAttr.screenCapturePackage
                                    CheckupRow(
                                        title = "Screen capture",
                                        subtitle = when {
                                            capturing != null -> "$capturing captures your screen now"
                                            !shizukuAttr.shizukuAvailable -> "Screen capture is not watched. It needs Shizuku."
                                            !monitorServiceRunning -> "Checked only while ATIS is open"
                                            else -> "No app captures the screen. Checked each minute."
                                        },
                                        pillText = if (capturing != null) "Check" else if (shizukuAttr.shizukuAvailable) "Clear" else "Off",
                                        tone = if (capturing != null) StatusTone.WARNING else if (shizukuAttr.shizukuAvailable) StatusTone.GOOD else StatusTone.MUTED,
                                        icon = when {
                                            capturing != null -> Icons.Rounded.Warning
                                            shizukuAttr.shizukuAvailable -> Icons.Rounded.CheckCircle
                                            else -> Icons.AutoMirrored.Rounded.HelpOutline
                                        },
                                        onClick = { selectedTab = 1 }
                                    )
                                    CheckupRow(
                                        title = "Calls & Accessibility",
                                        subtitle = if (callAlerts > 0) "$callAlerts app(s) recorded during a call" else "No call-tapping signals",
                                        pillText = if (callAlerts > 0) "Check" else "Clear",
                                        tone = if (callAlerts > 0) StatusTone.CRITICAL else StatusTone.GOOD,
                                        icon = if (callAlerts > 0) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                                        onClick = { selectedTab = 1 }
                                    )
                                    val rfTone = when {
                                        rfResult?.severity == SurveillanceSeverity.CRITICAL || liveGnss?.severity == SurveillanceSeverity.CRITICAL -> StatusTone.CRITICAL
                                        !capStatus.hasPhoneState || !capStatus.hasLocation -> StatusTone.WARNING
                                        else -> StatusTone.GOOD
                                    }
                                    val rfPill = when {
                                        rfTone == StatusTone.CRITICAL -> "Check"
                                        !capStatus.hasPhoneState || !capStatus.hasLocation -> "Setup"
                                        else -> rfResult?.networkGeneration ?: "OK"
                                    }
                                    CheckupRow(
                                        title = "Cell Tower & GPS",
                                        subtitle = if (!capStatus.hasPhoneState || !capStatus.hasLocation) "Needs Phone & Location permission" else (rfResult?.cellSummary ?: "Checking..."),
                                        pillText = rfPill,
                                        tone = rfTone,
                                        icon = if (rfTone == StatusTone.GOOD) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                                        onClick = { selectedTab = 2 }
                                    )
                                    val appTone = when {
                                        userCaCount > 0 -> StatusTone.CRITICAL
                                        appRiskCount > 0 -> StatusTone.WARNING
                                        else -> StatusTone.GOOD
                                    }
                                    CheckupRow(
                                        title = "Apps & Certificates",
                                        subtitle = if (userCaCount > 0) "$userCaCount custom CA cert(s) • $appRiskCount priority item(s)" else "$privacySummary",
                                        pillText = if (userCaCount > 0) "Check" else if (appRiskCount > 0) "Review" else "OK",
                                        tone = appTone,
                                        icon = if (appTone == StatusTone.GOOD) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                                        onClick = { selectedTab = 2 }
                                    )
                                    val boot = keyAttest?.trust
                                    val (sysTone, sysPill) = when {
                                        tamperCount > 0 || boot == BootTrust.FAILED -> StatusTone.CRITICAL to "Check"
                                        boot == BootTrust.VERIFIED -> StatusTone.GOOD to "OK"
                                        else -> StatusTone.WARNING to "Unknown"
                                    }
                                    CheckupRow(
                                        title = "System & Boot Integrity",
                                        subtitle = when {
                                            tamperCount > 0 -> "Signs of root or hooking tools"
                                            else -> keyAttest?.detail ?: "Checking..."
                                        },
                                        pillText = sysPill,
                                        tone = sysTone,
                                        icon = when (sysTone) {
                                            StatusTone.CRITICAL -> Icons.Rounded.ErrorOutline
                                            StatusTone.GOOD -> Icons.Rounded.CheckCircle
                                            else -> Icons.AutoMirrored.Rounded.HelpOutline
                                        },
                                        onClick = { selectedTab = 3 }
                                    )
                                    var checkRevoked by remember { mutableStateOf(AttestationStatusList.isEnabled(context)) }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().toggleable(value = checkRevoked, role = Role.Switch) {
                                            checkRevoked = it
                                            AttestationStatusList.setEnabled(context, it)
                                        },
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text("Check for leaked keys", fontWeight = FontWeight.SemiBold)
                                            Text("Downloads Google's public list about once a day. Nothing about this phone is sent.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Switch(checked = checkRevoked, onCheckedChange = null)
                                    }
                                }
                            }
                            item {
                                GroupedSection(title = "24/7 Watchdog & Local DNS Filter") {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text("24/7 Background Watchdog", fontWeight = FontWeight.SemiBold)
                                            Text(
                                                if (monitorServiceRunning) {
                                                    "Active — watching screen-off mic/cam, calls & 2G drops" + when (gpsState) {
                                                        GpsWatchState.PAUSED -> ". GPS checks are paused."
                                                        GpsWatchState.NO_PERMISSION -> ". GPS checks need the Location permission."
                                                        else -> ""
                                                    }
                                                }
                                                else "Off — only checks while ATIS is open",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Switch(
                                            checked = monitorServiceRunning,
                                            onCheckedChange = { enable ->
                                                SentinelMonitorService.setEnabled(context, enable)
                                            }
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    var quietHours by remember { mutableStateOf(SentinelAlerts.quietHours(context)) }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().toggleable(value = quietHours, role = Role.Switch) {
                                            quietHours = it
                                            SentinelAlerts.setQuietHours(context, it)
                                        },
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text("Quiet hours", fontWeight = FontWeight.SemiBold)
                                            Text("Alerts between 22:00 and 07:00 arrive without sound", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Switch(checked = quietHours, onCheckedChange = null)
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text("Tracker & Spyware DNS Sinkhole", fontWeight = FontWeight.SemiBold)
                                            Text("Uses Android's 1 VPN slot to block tracker domains locally", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Switch(
                                            checked = firewallState.isActive,
                                            onCheckedChange = { enable ->
                                                if (enable) {
                                                    showVpnConflictDialog = true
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
                            item {
                                var showDetailsAndLimits by remember { mutableStateOf(false) }
                                val isSamsung = integritySnap?.isSamsungDevice == true
                                GroupedSection(title = "Device Details & How ATIS Works") {
                                    TextButton(onClick = { showDetailsAndLimits = !showDetailsAndLimits }) {
                                        Text(
                                            if (showDetailsAndLimits) "Hide hardware indicators, green dot & OS limits ▴"
                                            else "Show hardware indicators, green dot & OS limits ▾"
                                        )
                                    }
                                    if (showDetailsAndLimits) {
                                        integritySnap?.let { s ->
                                            KeyValueRow("Device", "${s.manufacturer} ${s.model}")
                                            KeyValueRow("OS / Patch", "${s.androidVersion} • ${s.securityPatch}")
                                            KeyValueRow("Verified Boot", keyAttest?.verifiedBootFromTee ?: s.verifiedBootState)
                                            keyAttest?.deviceLockedFromTee?.let { locked ->
                                                KeyValueRow("Bootloader Lock (TEE)", if (locked) "Locked" else "UNLOCKED")
                                            }
                                            KeyValueRow(
                                                "Root & Hook Check",
                                                if (s.tamperSignals.isEmpty()) "No su, Frida, or LSPosed hooks detected"
                                                else s.tamperSignals.joinToString("; ")
                                            )
                                            KeyValueRow("USB Debugging", if (s.usbDebuggingEnabled) "Enabled (Turn off when not coding)" else "Off")
                                        }
                                        KeyValueRow(
                                            "Hardware Key Check",
                                            if (keyAttest?.insideSecureHardware == true) "Hardware-backed security chip active" else "Software-only or unavailable"
                                        )
                                        KeyValueRow(
                                            "App Attribution (Shizuku)",
                                            if (shizukuAttr.shizukuAvailable) "Connected (app names visible)" else "Off (Android hides app names)"
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            if (isSamsung) "Why Samsung's Green Dot Differs from ATIS"
                                            else "Why Android's Green Dot Differs from ATIS",
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Text(
                                            "Android's green privacy dot shows when a mic or camera is open right now, and Quick Settings only keeps a short recent list. ATIS logs timestamps locally 24/7, flags screen-off opens, and checks call-tapping, certificates, and GPS/cell signals together.",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text("What Android Cannot Verify", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                        AtisContextCorrelator.ANDROID_LIMITATIONS.forEach { lim ->
                                            Text("• $lim", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }

                    1 -> {
                        item {
                            GroupedSection(title = "Ask About Your Phone") {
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
                        if (classifiedLive.isEmpty()) {
                            item {
                                GroupedSection(title = "Live Sensor Activity") {
                                    Text(
                                        "No live camera, microphone, or screen-capture opens observed in this session yet. Keep 24/7 Watchdog on to catch background or screen-off opens.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        items(classifiedLive) { item ->
                            val (tone, icon) = when (item.classification) {
                                AtisClassification.EXPECTED_CONSISTENT -> StatusTone.GOOD to Icons.Rounded.CheckCircle
                                AtisClassification.UNUSUAL -> StatusTone.WARNING to Icons.Rounded.Warning
                                AtisClassification.UNEXPLAINED -> StatusTone.CRITICAL to Icons.Rounded.ErrorOutline
                                AtisClassification.INSUFFICIENT_EVIDENCE -> StatusTone.MUTED to Icons.AutoMirrored.Rounded.HelpOutline
                            }
                            AtisThreeLayerCard(
                                headline = item.plainHeadline,
                                pillText = item.classification.shortPillLabel,
                                pillTone = tone,
                                pillIcon = icon,
                                contextSummary = "${timeFmt.format(Date(item.timestampMs))} • ${item.detail}",
                                technicalProof = listOf(
                                    "Classification: ${item.classification.label}",
                                    "App: ${item.packageName ?: "Hidden by Android"}",
                                    "Source: ${item.evidenceSource}",
                                    "Limit: ${item.limitations}"
                                )
                            )
                        }

                        item {
                            GroupedSection(title = "Timeline Filter & Evidence Export") {
                                OutlinedTextField(
                                    value = historyQuery,
                                    onValueChange = { historyQuery = it },
                                    label = { Text("Search timeline (app, sensor, status)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(6.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    listOf("All", "Alerts", "Mic & Cam", "Calls", "Cell & GPS").forEach { mode ->
                                        FilterChip(
                                            selected = activityFilter == mode,
                                            onClick = { activityFilter = mode },
                                            label = { Text(mode) }
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                val matching = if (historyQuery.isBlank()) persistedEvents else eventDao.search(historyQuery.trim())
                                                val devLabel = "${Build.MANUFACTURER} ${Build.MODEL}"
                                                val exported = EvidenceReportExporter.exportMarkdown(devLabel, matching)
                                                val dir = File(context.filesDir, "atis_reports").apply { mkdirs() }
                                                val outFile = File(dir, "atis_evidence_${System.currentTimeMillis()}.md")
                                                outFile.writeText(exported.markdown)
                                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                                                withContext(Dispatchers.Main) {
                                                    exportStatus = "Ready • SHA-256: ${exported.sha256Hex.take(16)}..."
                                                    val share = Intent(Intent.ACTION_SEND).apply {
                                                        type = "text/markdown"
                                                        putExtra(Intent.EXTRA_STREAM, uri)
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    runCatching { context.startActivity(Intent.createChooser(share, "Share ATIS Evidence Report")) }
                                                }
                                            }
                                        }
                                    ) { Text("Export & Share Report (.md)") }
                                    OutlinedButton(
                                        onClick = { showClearHistoryDialog = true },
                                        enabled = persistedEvents.isNotEmpty()
                                    ) { Text("Clear History (${persistedEvents.size})") }
                                }
                                Spacer(Modifier.height(6.dp))
                                var showBackupBox by remember { mutableStateOf(false) }
                                TextButton(onClick = { showBackupBox = !showBackupBox }) {
                                    Text(if (showBackupBox) "Hide Encrypted Backup (.ombk) ▴" else "Encrypted Backup & Restore (.ombk) ▾")
                                }
                                if (showBackupBox) {
                                    OutlinedTextField(
                                        value = backupPass,
                                        onValueChange = { backupPass = it },
                                        label = { Text("Backup passphrase (6+ chars)") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                if (backupPass.length < 6) {
                                                    exportStatus = "Enter at least 6 characters for backup passphrase."
                                                    return@OutlinedButton
                                                }
                                                val passphrase = backupPass.toCharArray()
                                                saver.save("atis_backup_${System.currentTimeMillis()}.ombk", "application/octet-stream") {
                                                    SentinelDatabase.backup(context).export(it, passphrase)
                                                }
                                            }
                                        ) { Text("Save Backup (.ombk)") }
                                        OutlinedButton(
                                            onClick = {
                                                if (backupPass.length < 6) {
                                                    exportStatus = "Enter the backup passphrase (6+ chars) first."
                                                    return@OutlinedButton
                                                }
                                                openBackup.launch(arrayOf("*/*"))
                                            }
                                        ) { Text("Restore Backup (.ombk)") }
                                    }
                                }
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
                            val matchesQuery = historyQuery.isBlank() ||
                                ev.detail.contains(historyQuery, ignoreCase = true) ||
                                (ev.packageName?.contains(historyQuery, ignoreCase = true) == true) ||
                                ev.classification.contains(historyQuery, ignoreCase = true)
                            val matchesType = when (activityFilter) {
                                "Alerts" -> ev.classification == AtisClassification.UNEXPLAINED.label || ev.classification == AtisClassification.UNUSUAL.label
                                "Mic & Cam" -> ev.eventType == "MICROPHONE" || ev.eventType == "CAMERA" || ev.eventType == "SCREEN_CAPTURE"
                                "Calls" -> ev.eventType == "CALL_CONTEXT"
                                "Cell & GPS" -> ev.eventType.startsWith("RF_") || ev.eventType.startsWith("GNSS")
                                else -> true
                            }
                            matchesQuery && matchesType
                        }
                        if (filteredHistory.isEmpty()) {
                            item {
                                GroupedSection(title = "No Saved Events Yet") {
                                    Text(
                                        if (historyQuery.isBlank()) "Events from live sensors, calls, and 2G tower checks will appear here as they happen."
                                        else "No saved events match \"$historyQuery\".",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        items(filteredHistory, key = { it.id }) { ev ->
                            val (tone, icon, shortLabel) = when (ev.classification) {
                                AtisClassification.EXPECTED_CONSISTENT.label -> Triple(StatusTone.GOOD, Icons.Rounded.CheckCircle, AtisClassification.EXPECTED_CONSISTENT.shortPillLabel)
                                AtisClassification.UNUSUAL.label -> Triple(StatusTone.WARNING, Icons.Rounded.Warning, AtisClassification.UNUSUAL.shortPillLabel)
                                AtisClassification.UNEXPLAINED.label -> Triple(StatusTone.CRITICAL, Icons.Rounded.ErrorOutline, AtisClassification.UNEXPLAINED.shortPillLabel)
                                else -> Triple(StatusTone.MUTED, Icons.AutoMirrored.Rounded.HelpOutline, AtisClassification.INSUFFICIENT_EVIDENCE.shortPillLabel)
                            }
                            val mappedClass = AtisClassification.entries.firstOrNull { it.label == ev.classification }
                                ?: AtisClassification.INSUFFICIENT_EVIDENCE
                            AtisThreeLayerCard(
                                headline = AtisContextCorrelator.humanEventTitle(ev.eventType, mappedClass),
                                pillText = shortLabel,
                                pillTone = tone,
                                pillIcon = icon,
                                contextSummary = "${timeFmt.format(Date(ev.timestampMs))} • ${ev.detail}",
                                technicalProof = listOf(
                                    "Classification: ${ev.classification}",
                                    "App: ${ev.packageName ?: "Hidden by Android"}",
                                    "Source: ${ev.evidenceSource}",
                                    "Limit: ${ev.limitations}"
                                )
                            )
                        }
                    }

                    2 -> {
                        item {
                            GroupedSection(title = "Cell Tower & GPS Spoof Check") {
                                rfResult?.let { rf ->
                                    KeyValueRow("Cellular Network", rf.networkGeneration)
                                    KeyValueRow("2G Downgrade Alert", if (rf.downgradedTo2G) "DETECTED" else "None")
                                    KeyValueRow("New 2G Cell", if (rf.newCell) "Yes" else "No")
                                    Text(
                                        if (rf.networkGeneration == "Permission Needed") "Grant Phone & Location permission so ATIS can check for 2G downgrades and GPS spoofing."
                                        else rf.cellSummary,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                if (!capStatus.hasPhoneState || !capStatus.hasLocation) {
                                    Spacer(Modifier.height(6.dp))
                                    OutlinedButton(onClick = { permLauncher.launch(SENSOR_PERMISSIONS) }) { Text("Grant Phone & Location") }
                                }
                                liveGnss?.let { g ->
                                    Spacer(Modifier.height(6.dp))
                                    KeyValueRow("Live GPS Check", g.summary)
                                }
                            }
                        }
                        item {
                            GroupedSection(title = "Blocked & Logged Connections (${firewallState.recentLogs.size})") {
                                if (firewallState.recentLogs.isEmpty()) {
                                    Text(
                                        if (firewallState.isActive) "Waiting for network activity..." else "Turn on the Tracker & Spyware DNS Sinkhole on the Checkup tab to inspect connections.",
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
                            GroupedSection(title = "Installed Apps (${appIdentities.size} user apps)") {
                                Text(
                                    "A familiar name or store confirms identity, though any app can still request sensitive data if granted permissions.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                AppIdentityInspector.secureFolderIsolationNote(integritySnap?.isSamsungDevice == true)?.let { note ->
                                    Spacer(Modifier.height(4.dp))
                                    Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = appQuery,
                                    onValueChange = { appQuery = it },
                                    label = { Text("Search app name, package, or store") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(6.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    listOf("All", "Mic / Cam", "Location", "Sideloaded", "Special Access").forEach { mode ->
                                        FilterChip(
                                            selected = appFilter == mode,
                                            onClick = { appFilter = mode },
                                            label = { Text(mode) }
                                        )
                                    }
                                }
                            }
                        }
                        val filteredApps = appIdentities.filter { a ->
                            val installerHuman = AppIdentityInspector.humanInstallerLabel(a.installerPackage)
                            val matchesQuery = appQuery.isBlank() ||
                                a.packageName.contains(appQuery, ignoreCase = true) ||
                                a.appLabel.contains(appQuery, ignoreCase = true) ||
                                installerHuman.contains(appQuery, ignoreCase = true) ||
                                (a.installerPackage?.contains(appQuery, ignoreCase = true) == true)
                            val isSideloaded = !AppSource.isTrusted(context, a.installerPackage)
                            val matchesFilter = when (appFilter) {
                                "Mic / Cam" -> "CAMERA" in a.grantedSensitivePermissions || "RECORD_AUDIO" in a.grantedSensitivePermissions
                                "Location" -> "ACCESS_FINE_LOCATION" in a.grantedSensitivePermissions || "ACCESS_COARSE_LOCATION" in a.grantedSensitivePermissions
                                "Sideloaded" -> isSideloaded
                                "Special Access" -> a.specialAccessGrants.isNotEmpty()
                                else -> true
                            }
                            matchesQuery && matchesFilter
                        }
                        items(filteredApps.take(40), key = { it.packageName }) { app ->
                            AtisThreeLayerCard(
                                headline = "${app.appLabel} (v${app.versionName})",
                                pillText = AppIdentityInspector.humanInstallerLabel(app.installerPackage),
                                pillTone = if (AppSource.isTrusted(context, app.installerPackage)) StatusTone.GOOD else StatusTone.INFO,
                                pillIcon = null,
                                contextSummary = if (app.grantedSensitivePermissions.isEmpty()) {
                                    "No sensitive mic, camera, or location permissions."
                                } else {
                                    "Access: ${app.grantedSensitivePermissions.joinToString { AppIdentityInspector.humanPermissionLabel(it) }}"
                                },
                                technicalProof = listOfNotNull(
                                    "Package: ${app.packageName}",
                                    "Installer ID: ${app.installerPackage ?: "none"}",
                                    "Signer SHA-256: ${app.signingCertSha256?.take(23) ?: "Unavailable"}",
                                    app.specialAccessGrants.takeIf { it.isNotEmpty() }?.let { "Special Access: ${it.joinToString()}" }
                                ),
                                actionLabel = "App Info / Revoke",
                                onAction = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.fromParts("package", app.packageName, null)
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                }
                            )
                        }
                        if (filteredApps.size > 40) {
                            item {
                                Text(
                                    "Showing top 40 of ${filteredApps.size} matching apps — use Search above to find any app.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    else -> {
                        item {
                            val guideTitle = if (integritySnap?.isSamsungDevice == true) "Samsung Hardening Guide" else "Android Hardening Guide"
                            GroupedSection(title = guideTitle) {
                                hardeningItems.forEach { item ->
                                    Text(item.title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                    Text(item.guidance, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    val btnLabel = when (item.settingsAction) {
                                        Settings.ACTION_PRIVACY_SETTINGS -> "Open Privacy Settings"
                                        Settings.ACTION_ACCESSIBILITY_SETTINGS -> "Open Accessibility"
                                        Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS -> "Open Developer Options"
                                        Settings.ACTION_SECURITY_SETTINGS -> "Open Security Settings"
                                        else -> "Open Settings"
                                    }
                                    OutlinedButton(
                                        onClick = { SystemIntegrityInspector.openSettingsSafely(context, item.settingsAction) }
                                    ) {
                                        Text(btnLabel)
                                    }
                                    Spacer(Modifier.height(6.dp))
                                }
                            }
                        }
                        item {
                            val allRisks = auditReport?.risks.orEmpty()
                            val highPriority = allRisks.filter { it.severity != SurveillanceSeverity.INFO }
                            val infoItems = allRisks.filter { it.severity == SurveillanceSeverity.INFO && it.category != CausalityAndPersistenceAuditor.FAMILY_PROTECTION }
                            var showInfoItems by remember { mutableStateOf(false) }

                            GroupedSection(title = "Apps That Can Run Deeply (${highPriority.size} priority)") {
                                allRisks.filter { it.category == CausalityAndPersistenceAuditor.FAMILY_PROTECTION }.forEach { guard ->
                                    Text(guard.appLabel ?: guard.subject, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    Text(guard.detail, style = MaterialTheme.typography.bodySmall)
                                    Spacer(Modifier.height(6.dp))
                                }
                                if (highPriority.isEmpty()) {
                                    Text("No high-priority Device Admin, debuggable, keyboard, proxy, or custom-certificate risks found.")
                                } else {
                                    highPriority.take(25).forEach { r ->
                                        val (rTone, rIcon, rShort) = if (r.severity == SurveillanceSeverity.CRITICAL) {
                                            Triple(StatusTone.CRITICAL, Icons.Rounded.ErrorOutline, "Check")
                                        } else {
                                            Triple(StatusTone.WARNING, Icons.Rounded.Warning, "Review")
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                r.appLabel ?: r.subject,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f)
                                            )
                                            StatusPill(rShort, rTone, icon = rIcon, contentDescription = "Severity: $rShort")
                                        }
                                        Text(r.detail, style = MaterialTheme.typography.bodySmall)
                                        val fixIntent: Pair<String, Intent>? = when (r.category) {
                                            "USER_CA_CERT" -> "Open Security / Certs" to Intent(Settings.ACTION_SECURITY_SETTINGS)
                                            "NETWORK_IME" -> "Open Keyboard Settings" to Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
                                            "HTTP_PROXY" -> "Open Wi-Fi Settings" to Intent(Settings.ACTION_WIFI_SETTINGS)
                                            else -> if (r.subject.contains(".")) {
                                                "App Info" to Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.fromParts("package", r.subject, null)
                                                )
                                            } else null
                                        }
                                        fixIntent?.let { (lbl, act) ->
                                            TextButton(
                                                onClick = { runCatching { context.startActivity(act.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                                            ) { Text(lbl) }
                                        }
                                        Spacer(Modifier.height(6.dp))
                                    }
                                }
                                if (infoItems.isNotEmpty()) {
                                    TextButton(onClick = { showInfoItems = !showInfoItems }) {
                                        Text(
                                            if (showInfoItems) "Hide store-less / background apps (${infoItems.size}) ▴"
                                            else "Show store-less / background apps (${infoItems.size}) ▾"
                                        )
                                    }
                                    if (showInfoItems) {
                                        infoItems.take(25).forEach { r ->
                                            Text(
                                                "${r.appLabel ?: r.subject} • ${r.category}",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(r.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Spacer(Modifier.height(4.dp))
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            var updateMessage by remember { mutableStateOf<String?>(null) }
                            ReleaseUpdateCard(
                                updater = AppUpdater,
                                schedule = AppUpdateWorker,
                                onMessage = { updateMessage = it },
                                note = "New detection rules come with new versions. For this, ATIS asks GitHub once a day and needs the right to " +
                                    "install apps, which it flags in other apps. It installs only its own APK, signed with the same key."
                            )
                            updateMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                        item {
                            var showForensicsTools by remember { mutableStateOf(false) }
                            GroupedSection(title = "Privacy Hygiene & Forensics Tools") {
                                Text(
                                    "Strip tracking tags from links, remove GPS/EXIF from photos, and inspect system sleep & app exits.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { showForensicsTools = !showForensicsTools }) {
                                    Text(if (showForensicsTools) "Hide Forensics & Hygiene Tools ▴" else "Open Forensics & Hygiene Tools ▾")
                                }
                                if (showForensicsTools) {
                                    ForensicsLabSections(
                                        cameraStatus = shizukuAttr.cameraClients.values.firstOrNull() ?: "Monitoring",
                                        micStatus = shizukuAttr.audioClients.firstOrNull()?.packageName ?: "Monitoring",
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
        if (showVpnConflictDialog) {
            VpnSlotDialog(
                filterName = "the ATIS Local DNS Filter",
                onConfirm = {
                    val prep = VpnService.prepare(context)
                    if (prep != null) {
                        vpnLauncher.launch(prep)
                    } else {
                        LocalFirewallVpnService.setDnsSinkholeMode(context, true)
                        context.startForegroundService(Intent(context, LocalFirewallVpnService::class.java))
                    }
                },
                onDismiss = { showVpnConflictDialog = false }
            )
        }
    }
}
}

private val SENSOR_PERMISSIONS = arrayOf(
    Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION
)

@Composable
internal fun SetupSection(steps: List<SetupStep>, onStep: (SetupStep) -> Unit) {
    GroupedSection(title = "Setup (${steps.count { !it.optional }} open)") {
        steps.forEach { step ->
            Text(if (step.optional) "Optional. ${step.text}" else step.text, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { onStep(step) }) { Text(step.button) }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FindingsSection(findings: List<FindingEntity>, timeFmt: SimpleDateFormat, onSeen: (Long) -> Unit, onExpected: (Long) -> Unit) {
    val context = LocalContext.current
    var showHandled by remember { mutableStateOf(false) }
    val (open, handled) = findings.partition { it.status == FindingStatus.OPEN.name }
    GroupedSection(title = "Findings (${open.size} open)") {
        (if (showHandled) findings else open).take(30).forEach { finding ->
            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                Row(horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(finding.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    val critical = finding.severity == SurveillanceSeverity.CRITICAL.name
                    StatusPill(
                        text = when (finding.status) {
                            FindingStatus.ACKNOWLEDGED.name -> "Seen"
                            FindingStatus.EXPECTED.name -> "Expected"
                            else -> if (critical) "Check" else "Unusual"
                        },
                        tone = if (finding.status != FindingStatus.OPEN.name) StatusTone.MUTED else if (critical) StatusTone.CRITICAL else StatusTone.WARNING
                    )
                }
                Text(finding.detail, style = MaterialTheme.typography.bodySmall)
                Text(
                    "First ${timeFmt.format(Date(finding.firstSeenMs))}, last ${timeFmt.format(Date(finding.lastSeenMs))}, seen ${finding.occurrences}×",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (finding.status == FindingStatus.OPEN.name) TextButton(onClick = { onSeen(finding.id) }) { Text("Seen") }
                    if (finding.status != FindingStatus.EXPECTED.name) {
                        TextButton(onClick = { onExpected(finding.id) }) { Text("This is expected") }
                    }
                    val installed = remember(finding.subject) { runCatching { context.packageManager.getApplicationInfo(finding.subject, 0) }.isSuccess }
                    if (installed) {
                        TextButton(
                            onClick = {
                                val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", finding.subject, null))
                                runCatching { context.startActivity(details.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            }
                        ) { Text("App info") }
                    }
                }
            }
        }
        if (handled.isNotEmpty()) {
            TextButton(onClick = { showHandled = !showHandled }) {
                Text(if (showHandled) "Hide handled findings" else "Show handled findings (${handled.size})")
            }
        }
        Text(
            "\"This is expected\" hides a finding for ${FindingSink.EXPECTED_DAYS} days, or until the app is signed by someone else.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private suspend fun restoreBackup(context: Context, uri: Uri, passphrase: CharArray): String = withContext(Dispatchers.IO) {
    fun open() = checkNotNull(context.contentResolver.openInputStream(uri)) { "The file could not be opened." }
    val backup = SentinelDatabase.backup(context)
    try {
        open().use { backup.verify(it, passphrase) }
        // Nothing may touch the database between closing it and the restart.
        context.stopService(Intent(context, SentinelMonitorService::class.java))
        try {
            open().use { backup.restore(it, passphrase) }
        } finally {
            ProcessRestarter.restart(context)
        }
        "Restored. Restarting."
    } catch (e: Exception) {
        e.message ?: "The backup could not be read."
    }
}

@Composable
private fun CheckupRow(
    title: String,
    subtitle: String,
    pillText: String,
    tone: StatusTone,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        StatusPill(text = pillText, tone = tone, icon = icon, contentDescription = "$title: $pillText")
    }
}

@Composable
private fun AtisThreeLayerCard(
    headline: String,
    pillText: String,
    pillTone: StatusTone,
    pillIcon: androidx.compose.ui.graphics.vector.ImageVector?,
    contextSummary: String,
    technicalProof: List<String>,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    var showProof by remember { mutableStateOf(false) }
    GroupedSection(title = headline) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = contextSummary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            StatusPill(
                text = pillText,
                tone = pillTone,
                icon = pillIcon,
                contentDescription = "Status: $pillText"
            )
        }
        if (technicalProof.isNotEmpty() || (actionLabel != null && onAction != null)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (technicalProof.isNotEmpty()) {
                    TextButton(onClick = { showProof = !showProof }) {
                        Text(if (showProof) "Hide technical proof ▴" else "Show technical proof ▾")
                    }
                }
                if (actionLabel != null && onAction != null) {
                    TextButton(onClick = onAction) {
                        Text(actionLabel)
                    }
                }
            }
            if (showProof) {
                technicalProof.forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
