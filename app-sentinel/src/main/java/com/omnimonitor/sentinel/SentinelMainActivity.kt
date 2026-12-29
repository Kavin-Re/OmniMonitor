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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.feature.forensics.ForensicsScreen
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
    DisposableEffect(sensorMonitor) {
        sensorMonitor.start()
        onDispose { sensorMonitor.stop() }
    }

    val sensorEvents by sensorMonitor.events.collectAsState()
    val shizukuAttr by sensorMonitor.attribution.collectAsState()
    val firewallState by LocalFirewallVpnService.state.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Overview", "Call & Mic", "RF & GNSS", "Persistence")

    var callFindings by remember { mutableStateOf<List<CallTappingFinding>>(emptyList()) }
    var auditReport by remember { mutableStateOf<PersistenceAuditReport?>(null) }
    var rfResult by remember { mutableStateOf<RfIntegrityResult?>(null) }
    var keyAttest by remember { mutableStateOf<KeyAttestationStatus?>(null) }
    var privacySummary by remember { mutableStateOf("Tap Scan to audit permissions") }
    var deepSleep by remember { mutableStateOf(DeepSleepSnapshot(0L, 0L, 0L, 0f)) }

    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            context.startForegroundService(Intent(context, LocalFirewallVpnService::class.java))
        }
    }

    suspend fun runFullScan() = withContext(Dispatchers.IO) {
        val attr = sensorMonitor.refreshShizukuAttribution()
        val calls = CallTappingDetector.scan(context)
        val audit = CausalityAndPersistenceAuditor.runAudit(context, sensorMonitor.events.value)
        val rf = RfAndGnssIntegrityMonitor.inspectCellAndDowngrade(context)
        val ka = RfAndGnssIntegrityMonitor.checkHardwareKeyAttestation()
        val priv = PrivacyAuditor(context).auditInstalledApps()
        val ds = ForensicsTools.computeDeepSleep()
        withContext(Dispatchers.Main) {
            callFindings = calls
            auditReport = audit
            rfResult = rf
            keyAttest = ka
            val dangerousCount = priv.sumOf { it.dangerousPermissions.size }
            privacySummary = "$dangerousCount dangerous permission grants across ${priv.size} apps"
            deepSleep = ds
            @Suppress("UNUSED_VARIABLE")
            val ignored = attr
        }
    }

    LaunchedEffect(Unit) { runFullScan() }

    val criticalCount = sensorEvents.count { it.severity == SurveillanceSeverity.CRITICAL } +
        callFindings.count { it.severity == SurveillanceSeverity.CRITICAL } +
        (auditReport?.risks?.count { it.severity == SurveillanceSeverity.CRITICAL } ?: 0) +
        (if (rfResult?.severity == SurveillanceSeverity.CRITICAL) 1 else 0)

    val threatTone = when {
        criticalCount > 0 -> StatusTone.CRITICAL
        (auditReport?.risks?.any { it.severity == SurveillanceSeverity.WARNING } == true) -> StatusTone.WARNING
        else -> StatusTone.GOOD
    }

    Scaffold(
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("OmniSentinel", fontWeight = FontWeight.Bold)
                        Text(
                            "Counter-Surveillance • Call, RF & Persistence",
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
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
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
                                title = "COUNTER-SURVEILLANCE POSTURE",
                                value = if (criticalCount == 0) "Clear" else "$criticalCount Critical",
                                subtitle = "User CAs: ${auditReport?.risks?.count { it.category == "USER_CA_CERT" } ?: 0} • Call alerts: ${callFindings.size} • RF: ${rfResult?.networkGeneration ?: "..."}",
                                pillText = if (criticalCount == 0) "Nominal" else "Inspect",
                                pillTone = threatTone
                            )
                        }
                        item {
                            GroupedSection(title = "Hardware KeyAttestation & Privacy") {
                                KeyValueRow("KeyAttestation", keyAttest?.detail ?: "Checking...")
                                KeyValueRow("Permissions Audit", privacySummary)
                                KeyValueRow(
                                    "Shizuku Attribution",
                                    if (shizukuAttr.shizukuAvailable) "Connected (dumpsys enabled)" else "Unavailable (standard callbacks)"
                                )
                            }
                        }
                        item {
                            GroupedSection(title = "Local DNS Firewall") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Tracker & Spyware DNS Sinkhole")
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
                            GroupedSection(title = "Call-Tapping & Accessibility Guard") {
                                if (callFindings.isEmpty()) {
                                    Text("No suspicious call-tapping or non-system Accessibility captures detected.")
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
                        items(sensorEvents) { ev ->
                            GroupedSection(title = "${ev.sensorType} • ${if (ev.screenInteractive) "Screen ON" else "SCREEN OFF"}") {
                                Text(ev.detail, style = MaterialTheme.typography.bodySmall)
                                ev.attributedPackage?.let {
                                    Text("Attribution: $it", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    2 -> {
                        item {
                            GroupedSection(title = "Cellular 2G Downgrade & CellIdentity") {
                                val rf = rfResult
                                if (rf != null) {
                                    KeyValueRow("Network Generation", rf.networkGeneration)
                                    KeyValueRow("2G Downgrade Alert", if (rf.downgradedTo2G) "DETECTED" else "None")
                                    KeyValueRow("CellIdentity Jump", if (rf.cellIdentityJump) "DETECTED" else "None")
                                    Text(rf.cellSummary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        item {
                            GroupedSection(title = "GNSS Spoofing & Mock Provider Check") {
                                Text(
                                    "Monitors Location.isMock(), GnssMeasurementsEvent AGC vs C/N0 flatness, and GnssClock discontinuity jumps.",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Button(onClick = { scope.launch { runFullScan() } }) {
                                    Text("Re-check RF & GNSS")
                                }
                            }
                        }
                    }

                    else -> {
                        item {
                            GroupedSection(title = "Persistence Vectors (${auditReport?.risks?.size ?: 0})") {
                                val risks = auditReport?.risks.orEmpty()
                                if (risks.isEmpty()) {
                                    Text("No persistence risks flagged.")
                                } else {
                                    risks.take(25).forEach { r ->
                                        Text(
                                            "[${r.severity}] ${r.category}: ${r.subject}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(r.detail, style = MaterialTheme.typography.bodySmall)
                                        Spacer(Modifier.height(4.dp))
                                    }
                                }
                            }
                        }
                        item {
                            val bursts = auditReport?.causalityBursts.orEmpty()
                            GroupedSection(title = "Post-Sensor TX Causality (${bursts.size})") {
                                if (bursts.isEmpty()) {
                                    Text("No post-sensor TX bursts (>=64 KB) observed in the last 15m.")
                                } else {
                                    bursts.forEach { b ->
                                        Text("${b.packageName}: ${b.detail}", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        item {
                            ForensicsScreen(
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
    }
}
