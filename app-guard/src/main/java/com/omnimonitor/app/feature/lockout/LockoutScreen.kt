package com.omnimonitor.app.feature.lockout

import com.omniguard.app.PrivilegedShellExecutor
import com.omniguard.app.RootShellExecutor
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.SegmentedPillTabs
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omniguard.app.GuardMonitorService
import com.omnimonitor.app.core.dns.DnsDomainRuleRegistry
import com.omnimonitor.app.core.qr.QrCodeCard
import com.omnimonitor.app.core.qr.QrScannerDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LockoutRoute(
    usageAccessGranted: Boolean,
    modifier: Modifier = Modifier,
    initialTabIndex: Int = 0,
    onOpenDevices: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { AppDatabase.getInstance(context).lockDao() }

    val rules by dao.observeRules().collectAsState(initial = emptyList())
    val events by dao.observeLockEvents(30).collectAsState(initial = emptyList())
    var gamingDomainPackEnabled by remember { mutableStateOf(DnsDomainRuleRegistry.blockGamingDomains) }
    var vpnDnsSinkholeActive by remember { mutableStateOf(false) }
    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) {
            val vpnIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_START
            }
            androidx.core.content.ContextCompat.startForegroundService(context, vpnIntent)
            vpnDnsSinkholeActive = true
        }
    }
    val liveBanner by GameLockoutCoordinator.liveBanner.collectAsState()
    val liveServiceRunning by GuardMonitorService.isRunning.collectAsState()

    var selectedTab by remember(initialTabIndex) { mutableIntStateOf(initialTabIndex) }
    val safeModeActive = remember { com.omnimonitor.app.core.resilience.SelfCrashGuard.safeModeActive }
    val sharedOnly = com.omniguard.app.BuildConfig.SHARED_PHONE_ONLY
    val tabs = if (sharedOnly) {
        listOf("Overview", "Apps", "Rules", "Guard")
    } else {
        listOf("Overview", "Games", "Rules", "Guard", "Family")
    }
    var readinessExpanded by remember { mutableStateOf(false) }
    var deviceRole by remember { mutableStateOf(ParentCommandEngine.getRole(context)) }
    var pairedSecretInput by remember { mutableStateOf(ParentCommandEngine.getPairedSecretBase32(context).orEmpty()) }
    var commandTokenInput by remember { mutableStateOf("") }
    var generatedCommandToken by remember { mutableStateOf<String?>(null) }

    var discoveredGames by remember { mutableStateOf<List<DiscoveredGameApp>>(emptyList()) }
    var activeSuspensions by remember { mutableStateOf<List<LockSuspensionEntity>>(emptyList()) }
    var activePipJournals by remember { mutableStateOf<List<PipAppOpJournalEntity>>(emptyList()) }
    var usages by remember { mutableStateOf<List<LockPoolUsageEntity>>(emptyList()) }
    var totpConfig by remember { mutableStateOf<TotpConfigEntity?>(null) }
    var healthStatus by remember { mutableStateOf<ProtectionHealthStatus?>(null) }
    var drillMode by remember { mutableStateOf(GameLockoutCoordinator.drillModeEnabled) }
    var setupSecretBase32 by remember { mutableStateOf<String?>(null) }
    var setupRecoveryCodes by remember { mutableStateOf<List<String>>(emptyList()) }
    var totpInput by remember { mutableStateOf("") }
    var sharedPinInput by remember { mutableStateOf("") }
    var manualPkgInput by remember { mutableStateOf("") }
    var gameSearch by remember { mutableStateOf("") }
    var sleepEnabled by remember { mutableStateOf(GameLockoutCoordinator.sleepSchedule.enabled) }
    var studyEnabled by remember { mutableStateOf(GameLockoutCoordinator.studySchedule.enabled) }
    var mindfulPauseEnabled by remember { mutableStateOf(GameLockoutCoordinator.mindfulPauseEnabled) }
    var customRuleName by remember { mutableStateOf("") }
    var customRuleMins by remember { mutableStateOf("30") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var backupPassphrase by remember { mutableStateOf("") }
    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        if (uri != null && backupPassphrase.length >= 6) {
            scope.launch(Dispatchers.IO) {
                val res = runCatching {
                    val dbFile = context.getDatabasePath("omniguard.db")
                    AppDatabase.getInstance(context).openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        java.io.FileInputStream(dbFile).use { inp ->
                            com.omnimonitor.app.core.resilience.EncryptedBackupEngine.encryptChunked(inp, out, backupPassphrase.toCharArray())
                        }
                    }
                    "Encrypted backup exported."
                }.getOrElse { "Backup export failed: ${it.message}" }
                withContext(Dispatchers.Main) { statusMessage = res }
            }
        } else if (uri != null) {
            statusMessage = "Enter a backup passphrase (6+ chars) first."
        }
    }
    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null && backupPassphrase.length >= 6) {
            scope.launch(Dispatchers.IO) {
                val res = runCatching {
                    val tmpFile = java.io.File(context.cacheDir, "restore_omniguard.tmp.db")
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        java.io.FileOutputStream(tmpFile).use { out ->
                            com.omnimonitor.app.core.resilience.EncryptedBackupEngine.decryptChunked(inp, out, backupPassphrase.toCharArray())
                        }
                    }
                    val dbFile = context.getDatabasePath("omniguard.db")
                    AppDatabase.getInstance(context).close()
                    java.io.File(dbFile.absolutePath + "-wal").delete()
                    java.io.File(dbFile.absolutePath + "-shm").delete()
                    tmpFile.copyTo(dbFile, overwrite = true)
                    tmpFile.delete()
                    "Backup restored cleanly — restart OmniGuard to reload."
                }.getOrElse { "Backup restore failed: ${it.message}" }
                withContext(Dispatchers.Main) { statusMessage = res }
            }
        } else if (uri != null) {
            statusMessage = "Enter the backup passphrase (6+ chars) first."
        }
    }
    var showAdbSheet by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var autoSetChildAfterScan by remember { mutableStateOf(false) }
    var scannedChildRequest by remember { mutableStateOf<SignedChildRequest?>(null) }
    var liveA11yEnabled by remember { mutableStateOf(UrlBarGamingWatcher.isServiceEnabled(context)) }
    var liveUsageGranted by remember(usageAccessGranted) {
        mutableStateOf(usageAccessGranted || com.omnimonitor.app.core.PermissionChecker.hasUsageStatsPermission(context))
    }
    var attemptedA11yEnable by remember { mutableStateOf(false) }
    var showA11yPrePrompt by remember { mutableStateOf(false) }
    var quickPinRecoveryCodes by remember { mutableStateOf<List<String>>(emptyList()) }
    var useShuffledKeypad by remember { mutableStateOf(false) }
    var shuffledDigits by remember { mutableStateOf((0..9).shuffled()) }
    var unlockedUntilElapsedMs by remember { mutableStateOf(0L) }
    var unlockRemainingSec by remember { mutableIntStateOf(0) }
    val isFocusFirstMode = remember {
        com.omnimonitor.app.core.datastore.DataPlanPreferences.getAppExperienceModeSync(context) ==
            com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST
    }
    var showTechDiagnostics by remember { mutableStateOf(!isFocusFirstMode) }

    LaunchedEffect(unlockedUntilElapsedMs) {
        if (unlockedUntilElapsedMs <= 0L) {
            unlockRemainingSec = 0
            return@LaunchedEffect
        }
        while (true) {
            val rem = ((unlockedUntilElapsedMs - android.os.SystemClock.elapsedRealtime()) / 1000L).toInt()
            if (rem <= 0) {
                unlockedUntilElapsedMs = 0L
                unlockRemainingSec = 0
                totpInput = ""
                sharedPinInput = ""
                break
            }
            unlockRemainingSec = rem
            kotlinx.coroutines.delay(1_000L)
        }
    }

    suspend fun refreshState() {
        val a11yNow = UrlBarGamingWatcher.isServiceEnabled(context)
        val usageNow = com.omnimonitor.app.core.PermissionChecker.hasUsageStatsPermission(context)
        liveA11yEnabled = a11yNow
        liveUsageGranted = usageNow
        withContext(Dispatchers.IO) {
            val defaultRule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            discoveredGames = GameLockoutCoordinator.discoverInstalledGames(context, defaultRule.ruleId)
            activeSuspensions = dao.getActiveSuspensions()
            activePipJournals = dao.getActivePipJournals()
            totpConfig = dao.getTotpConfig()
            val nowUtc = TrustedTimeClock.now().trustedUtcMs
            val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, defaultRule.zoneId, defaultRule.resetHour)
            usages = listOfNotNull(dao.getPoolUsage(defaultRule.ruleId, cycleKey))
            val a11yExpected = ParentCommandEngine.hasLocalParentPin(context) || defaultRule.enabled
            healthStatus = ProtectionHealthMonitor.evaluate(
                context = context,
                usageAccessGranted = usageNow,
                accessibilityWatcherEnabled = a11yNow,
                accessibilityExpected = a11yExpected,
                heartbeatAgeMs = 0L
            )
        }
    }

    LaunchedEffect(Unit) { refreshState() }

    val partnerMode = totpConfig?.partnerMode == true
    val mainRule = rules.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }
    val mainUsage = usages.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }
    val usedMin = (mainUsage?.usedMs ?: 0L) / 60_000L
    val budgetMin = (mainRule?.dailyBudgetMs ?: 0L) / 60_000L
    val progress = if (budgetMin > 0L) (usedMin.toFloat() / budgetMin.toFloat()).coerceIn(0f, 1f) else 1f

    val secureScreen = partnerMode || generatedCommandToken != null || showQrScanner
    DisposableEffect(secureScreen) {
        val window = (context as? Activity)?.window
        if (secureScreen) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (secureScreen && !com.omnimonitor.app.core.security.AppLockGuard.flagSecureEnabled) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    suspend fun applyQuickPreset(minutes: Int, enable: Boolean) {
        val rule = mainRule ?: return
        val proposed = rule.copy(
            dailyBudgetMs = minutes * 60_000L,
            enabled = enable,
            updatedAtUtc = System.currentTimeMillis()
        )
        val preCheck = LockPolicyEngine.authorizeLoosening(rule, proposed, authGranted = false)
        if (preCheck is PolicyMutationResult.Allowed) {
            withContext(Dispatchers.IO) { dao.upsertRule(preCheck.rule) }
            if (enable) GameLockoutCoordinator.startEnforcementService(context)
            statusMessage = if (enable) "Active: ${minutes}m/day limit." else "Game guard paused."
            refreshState()
        } else {
            val noLockConfigured = !ParentCommandEngine.hasLocalParentPin(context) && totpConfig?.enabled != true
            val challenge = if (noLockConfigured) {
                TotpChallengeOutcome(authorized = true, message = "Updated")
            } else {
                withContext(Dispatchers.IO) {
                    TotpVerificationService.verifyWithPinOrTotp(context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime())
                }
            }
            if (challenge.authorized) {
                val allowed = LockPolicyEngine.authorizeLoosening(rule, proposed, authGranted = true)
                if (allowed is PolicyMutationResult.Allowed) {
                    withContext(Dispatchers.IO) { dao.upsertRule(allowed.rule) }
                    if (enable) GameLockoutCoordinator.startEnforcementService(context)
                    statusMessage = "Updated (${challenge.message})."
                    refreshState()
                }
            } else {
                statusMessage = "Enter TOTP in Security tab to loosen rule: ${challenge.message}"
            }
        }
    }

    val pmPower = remember { context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                resumeTick++
                scope.launch { refreshState() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val ignoringBatteryOpt = remember(selectedTab, resumeTick) {
        pmPower?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    }
    val canDrawOverlays = remember(selectedTab, resumeTick) { Settings.canDrawOverlays(context) }

    val isOwner = remember(selectedTab) { DeviceOwnerEnforcer.isDeviceOwner(context) }
    val effectiveRole = if (isOwner) DeviceRole.CHILD_MANAGED else deviceRole
    val isChildLocked = ChildModePolicy.isChildRestricted(effectiveRole, isOwner)

    if (showA11yPrePrompt) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showA11yPrePrompt = false },
            title = { Text("Enable Browser & App Watcher") },
            text = {
                Text("If Android 13–16 says 'Restricted setting', tap OK and come back here — we'll show the 1-tap App Info button to allow it.")
            },
            confirmButton = {
                Button(onClick = {
                    showA11yPrePrompt = false
                    attemptedA11yEnable = true
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }) { Text("Open Accessibility") }
            },
            dismissButton = {
                OutlinedButton(onClick = { showA11yPrePrompt = false }) { Text("Cancel") }
            }
        )
    }

    if (showQrScanner) {
        QrScannerDialog(
            title = "Scan Family / TOTP QR",
            hint = "Scan 2-Min Pair QR, Primary Phone Command QR, Time Request QR, or otpauth:// QR.",
            onScanned = { raw ->
                scope.launch {
                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                    val outcome = withContext(Dispatchers.IO) {
                        QrPairingAndCommandHandler.handleScannedPayload(context, dao, raw, nowUtc)
                    }
                    when (outcome) {
                        is QrFamilyOutcome.Paired -> {
                            pairedSecretInput = outcome.secretBase32
                            if (autoSetChildAfterScan && ChildModePolicy.canSwitchRole(deviceRole, DeviceRole.CHILD_MANAGED, isOwner, true)) {
                                deviceRole = DeviceRole.CHILD_MANAGED
                                ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
                                withContext(Dispatchers.IO) {
                                    GameLockoutCoordinator.activateChildProtectionDefaults(context)
                                }
                                statusMessage = "${outcome.message} Ready — My Space & Focus Guard active."
                            } else {
                                statusMessage = outcome.message
                            }
                            autoSetChildAfterScan = false
                        }
                        is QrFamilyOutcome.CommandApplied -> {
                            statusMessage = outcome.message
                        }
                        is QrFamilyOutcome.ChildRequestReceived -> {
                            scannedChildRequest = outcome.request
                            statusMessage = "Time request: +${outcome.request.requestedMinutes}m (${outcome.request.reason}). Choose Approve, +5m, or Talk Later below."
                        }
                        is QrFamilyOutcome.Rejected -> {
                            statusMessage = outcome.reason
                        }
                    }
                    refreshState()
                }
            },
            onDismiss = {
                showQrScanner = false
                autoSetChildAfterScan = false
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Game Lockout & Focus", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            val subtitle = when (effectiveRole) {
                DeviceRole.CHILD_MANAGED -> "PERSONAL SPACE • Protected by Focus Guard"
                DeviceRole.ADULT_PARENT -> "FAMILY PLAN • Paired Phone"
                DeviceRole.STANDALONE -> "Simple daily game limits, scheduled focus blocks & second-device lock."
            }
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (isChildLocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Pinned Pill Tab Bar so switching tabs works regardless of scroll position
        SegmentedPillTabs(
            tabs = tabs,
            selectedIndex = selectedTab,
            onSelect = { selectedTab = it }
        )

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {

        if (statusMessage != null) {
            item {
                GroupedSection {
                    Text(statusMessage!!, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (unlockedUntilElapsedMs > 0L && unlockRemainingSec > 0) {
            item {
                GroupedSection {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "PIN unlocked • Auto-locks in ${unlockRemainingSec / 60}m ${unlockRemainingSec % 60}s",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OutlinedButton(onClick = {
                            unlockedUntilElapsedMs = 0L
                            unlockRemainingSec = 0
                            totpInput = ""
                            sharedPinInput = ""
                            statusMessage = "Locked now."
                        }) {
                            Text("Lock Now")
                        }
                    }
                }
            }
        }

        val guardActive = ParentCommandEngine.hasLocalParentPin(context) || (mainRule?.enabled == true)
        if (guardActive && (!liveUsageGranted || !liveA11yEnabled)) {
            item {
                GroupedSection(title = "Permission Check") {
                    Text(
                        text = if (!liveUsageGranted && !liveA11yEnabled) {
                            "Usage Access and Browser/App Watcher are off. Focus Guard needs them to count time and catch browser YouTube."
                        } else if (!liveUsageGranted) {
                            "Usage Access was turned off — re-enable it so Focus Guard can track daily time."
                        } else if (attemptedA11yEnable) {
                            "Android 13–16 Restricted Settings guide: 1. Open App Info → 2. Tap ⋮ (top-right) → 3. Tap Allow restricted settings, then tap Enable Watcher."
                        } else {
                            "Browser/App Watcher is off — enable it to catch browser YouTube & settings tampering."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!liveUsageGranted) {
                            Button(
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Usage Access") }
                        }
                        if (!liveA11yEnabled) {
                            if (attemptedA11yEnable) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    android.net.Uri.parse("package:${context.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("App Info") }
                            }
                            Button(
                                onClick = { showA11yPrePrompt = true },
                                modifier = Modifier.weight(1f)
                            ) { Text("Enable Watcher") }
                        }
                    }
                }
            }
        }

        val pendingChecks = listOf(!liveUsageGranted, !liveServiceRunning, !ignoringBatteryOpt, !canDrawOverlays).count { it }
        if (pendingChecks > 0) {
            item {
                GroupedSection {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { readinessExpanded = !readinessExpanded },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Guard Readiness (${4 - pendingChecks}/4)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (readinessExpanded) "Tap to collapse setup checks" else "1-tap Fix Next, or tap to review all checks",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = {
                                when {
                                    !liveUsageGranted -> context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    !canDrawOverlays -> context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                    !ignoringBatteryOpt -> context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    !liveServiceRunning -> {
                                        GameLockoutCoordinator.startEnforcementService(context)
                                        statusMessage = "Live guard started."
                                    }
                                }
                            }) { Text("Fix Next") }
                            StatusPill(text = "$pendingChecks Pending", tone = StatusTone.WARNING)
                        }
                    }
                    if (readinessExpanded) {
                        Column(
                            modifier = Modifier.animateContentSize(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                "For Android 14/15 sideloaded installs: App Info -> ⋮ -> Allow restricted settings to enable Accessibility.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!liveUsageGranted) {
                                    OutlinedButton(onClick = {
                                        context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }) { Text("Usage Access") }
                                }
                                if (!canDrawOverlays) {
                                    Button(onClick = {
                                        context.startActivity(
                                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }) { Text("Allow Overlay") }
                                }
                                if (!liveServiceRunning) {
                                    Button(onClick = {
                                        GameLockoutCoordinator.startEnforcementService(context)
                                        statusMessage = "Live guard started."
                                    }) { Text("Start Guard") }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(appInfo)
                                }) { Text("App Info") }
                                if (!ignoringBatteryOpt) {
                                    OutlinedButton(onClick = {
                                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }) { Text("Unrestricted Battery") }
                                }
                            }
                        }
                    }
                }
            }
        }

        when (selectedTab) {
            // TAB 0: OVERVIEW
            0 -> {
                item {
                    val sem = LocalOmniSemanticColors.current
                    val left = (budgetMin - usedMin).coerceAtLeast(0L)
                    val ringColor = when {
                        progress >= 0.95f -> sem.critical
                        progress >= 0.75f -> sem.warning
                        else -> sem.good
                    }
                    val trackColor = MaterialTheme.colorScheme.surfaceVariant
                    GroupedSection {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier.size(72.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Canvas(modifier = Modifier.fillMaxSize()) {
                                    val stroke = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round)
                                    drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
                                    drawArc(color = ringColor, startAngle = -90f, sweepAngle = (1f - progress) * 360f, useCenter = false, style = stroke)
                                }
                                Text(
                                    text = "${left}m",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = if (mainRule?.enabled == true) "Focus Guard Active" else "Focus Guard Paused",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "${usedMin}m used • ${left}m left (${budgetMin}m cap)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = mainRule?.enabled == true,
                                onCheckedChange = { on -> scope.launch { applyQuickPreset(budgetMin.toInt(), on) } }
                            )
                        }

                        val streak = FocusStreakTracker.compute(usages, mainRule?.dailyBudgetMs ?: 0L)
                        if (streak.streakDays > 0) {
                            StatusPill(
                                text = "Focus Streak: ${streak.streakDays}d under budget (${streak.totalMinutesSaved}m saved)",
                                tone = StatusTone.GOOD
                            )
                        }

                            Text("1-Tap Focus Presets", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { scope.launch { applyQuickPreset(0, true) } }) { Text("Focus Now", maxLines = 1) }
                                OutlinedButton(onClick = { scope.launch { applyQuickPreset(30, true) } }) { Text("30m", maxLines = 1) }
                                OutlinedButton(onClick = { scope.launch { applyQuickPreset(60, true) } }) { Text("60m", maxLines = 1) }
                            }
                        }
                    }

                if (liveBanner != null) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text("Live Status: ${liveBanner!!.action.name}", fontWeight = FontWeight.Bold)
                                Text("${liveBanner!!.packageName} • ${liveBanner!!.remainingBudgetMs / 60_000L}m left")
                            }
                        }
                    }
                }

                item {
                    GroupedSection(title = "Quick Toggles") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(GameLockoutCoordinator.sleepSchedule.name)
                                Switch(checked = sleepEnabled, onCheckedChange = {
                                    sleepEnabled = it
                                    GameLockoutCoordinator.setScheduleEnabled(context, "sleep", it)
                                })
                            }
                            var holidayGraceOn by remember { mutableStateOf(ParentCommandEngine.getHolidayGraceMinutes(context) > 0) }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Holiday Grace (+30m extra)")
                                Switch(
                                    checked = holidayGraceOn,
                                    onCheckedChange = { enabled ->
                                        val mins = if (enabled) 30 else 0
                                        ParentCommandEngine.setHolidayGraceMinutes(context, mins)
                                        holidayGraceOn = enabled
                                        if (deviceRole == DeviceRole.ADULT_PARENT) {
                                            val b32 = ParentCommandEngine.getPairedSecretBase32(context)
                                            if (!b32.isNullOrBlank()) {
                                                val tok = ParentCommandEngine.signCommand(
                                                    TotpEngine.decodeBase32(b32),
                                                    ParentCommandType.SET_HOLIDAY_GRACE,
                                                    GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                    mins,
                                                    ParentCommandEngine.nextParentSequence(context),
                                                    TrustedTimeClock.now().trustedUtcMs
                                                ).toTokenString()
                                                P2pSyncQueue.enqueue(context, tok)
                                                WifiP2pSyncManager.triggerImmediateFlush(context)
                                            }
                                        }
                                        statusMessage = if (enabled) "Holiday Grace (+30m) enabled." else "Holiday Grace turned off."
                                    }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("10s Mindful Pause Before Games")
                                Switch(
                                    checked = mindfulPauseEnabled,
                                    onCheckedChange = {
                                        mindfulPauseEnabled = it
                                        GameLockoutCoordinator.setMindfulPauseEnabled(context, it)
                                    }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Block Web Games in Browsers")
                                Switch(
                                    checked = gamingDomainPackEnabled,
                                    onCheckedChange = {
                                        gamingDomainPackEnabled = it
                                        DnsDomainRuleRegistry.blockGamingDomains = it
                                        DnsDomainRuleRegistry.customDomainMatcher = if (it) {
                                            { domain -> GamingDomainPack.matchesGamingDomain(domain) != null }
                                        } else null
                                    }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Local DNS Sinkhole (In-App WebViews)")
                                    Text(
                                        "Blocks web games & YouTube embeds inside Telegram/WhatsApp/Discord.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = vpnDnsSinkholeActive,
                                    onCheckedChange = { enable ->
                                        if (enable) {
                                            DnsDomainRuleRegistry.blockGamingDomains = true
                                            gamingDomainPackEnabled = true
                                            DnsDomainRuleRegistry.customDomainMatcher = { domain ->
                                                GamingDomainPack.matchesGamingDomain(domain) != null ||
                                                    SharedAppSessionManager.isSharedTarget("webgame:$domain")
                                            }
                                            val prep = android.net.VpnService.prepare(context)
                                            if (prep != null) {
                                                vpnPrepareLauncher.launch(prep)
                                            } else {
                                                val vpnIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                                                    action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_START
                                                }
                                                androidx.core.content.ContextCompat.startForegroundService(context, vpnIntent)
                                                vpnDnsSinkholeActive = true
                                            }
                                        } else {
                                            val stopIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                                                action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_STOP
                                            }
                                            context.startService(stopIntent)
                                            vpnDnsSinkholeActive = false
                                        }
                                    }
                                )
                            }
                            if (!isChildLocked) {
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        val authRequired = ParentCommandEngine.hasLocalParentPin(context) ||
                                            withContext(Dispatchers.IO) { dao.getTotpConfig()?.enabled == true }
                                        if (authRequired) {
                                            val ok = withContext(Dispatchers.IO) {
                                                TotpVerificationService.verifyWithPinOrTotp(
                                                    context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                                                )
                                            }
                                            if (!ok.authorized) {
                                                statusMessage = "Enter Quick PIN or TOTP in Guard tab first to unlock all apps."
                                                return@launch
                                            }
                                        }
                                        val count = withContext(Dispatchers.IO) { GameLockoutCoordinator.releaseAllLocks(context) }
                                        statusMessage = "Unlocked all ($count entries restored)."
                                        refreshState()
                                    }
                                }) {
                                    Text("Unlock All Apps Now")
                                }
                            }
                    }
                }

                if (deviceRole == DeviceRole.STANDALONE) {
                    item {
                        var includeSpotify by remember { mutableStateOf(true) }
                        var includeYoutube by remember { mutableStateOf(true) }
                        var pinConfigured by remember { mutableStateOf(ParentCommandEngine.hasLocalParentPin(context)) }
                        GroupedSection(title = "Shared Phone Mode (1 Device)") {
                            Text(
                                text = "Share one phone cleanly: Calls, Messages, Banking & Work stay open, while Games, YouTube & Spotify stay locked behind a Quick PIN & Night Quiet.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            StatusPill(
                                text = if (pinConfigured) "Quick PIN active" else "No Quick PIN set yet",
                                tone = if (pinConfigured) StatusTone.GOOD else StatusTone.WARNING
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Include YouTube in Shared Lock", style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = includeYoutube, onCheckedChange = { includeYoutube = it })
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Include Spotify in Shared Lock", style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = includeSpotify, onCheckedChange = { includeSpotify = it })
                            }
                            var countOnlyYoutube by remember {
                                mutableStateOf(GameLockoutCoordinator.isCountOnlyYoutubeEnabled(context))
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Count YouTube in session time, but never close/lock it",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = countOnlyYoutube,
                                    onCheckedChange = { on ->
                                        countOnlyYoutube = on
                                        GameLockoutCoordinator.setCountOnlyYoutubeEnabled(context, on)
                                        statusMessage = if (on) {
                                            "YouTube set to Count-Only on this device (never closed/locked)."
                                        } else {
                                            "YouTube set to normal quota enforcement."
                                        }
                                    }
                                )
                            }
                            var blockShorts by remember {
                                mutableStateOf(UrlBarGamingWatcher.loadShortsBlockingPref(context))
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Block YouTube Shorts (App + Browser)",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = blockShorts,
                                    onCheckedChange = { on ->
                                        blockShorts = on
                                        UrlBarGamingWatcher.setShortsBlockingEnabled(context, on)
                                        statusMessage = if (on) {
                                            "YouTube Shorts guard enabled (App + Browser /shorts/)."
                                        } else {
                                            "YouTube Shorts guard disabled."
                                        }
                                    }
                                )
                            }
                            OutlinedTextField(
                                value = sharedPinInput,
                                onValueChange = { sharedPinInput = it.filter { c -> c.isDigit() }.take(8) },
                                label = { Text(if (pinConfigured) "New / Current Quick PIN (4–8 digits)" else "Set 4–8 Digit Quick PIN") },
                                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Shuffled keypad (anti-shoulder-surfing)", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = useShuffledKeypad,
                                    onCheckedChange = {
                                        useShuffledKeypad = it
                                        if (it) shuffledDigits = (0..9).shuffled()
                                    }
                                )
                            }
                            if (useShuffledKeypad) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    shuffledDigits.chunked(5).forEach { rowDigits ->
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            rowDigits.forEach { digit ->
                                                OutlinedButton(
                                                    onClick = {
                                                        if (sharedPinInput.length < 8) sharedPinInput += digit.toString()
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text(digit.toString()) }
                                            }
                                        }
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(
                                            onClick = { if (sharedPinInput.isNotEmpty()) sharedPinInput = sharedPinInput.dropLast(1) },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("⌫ Backspace") }
                                        OutlinedButton(
                                            onClick = { shuffledDigits = (0..9).shuffled() },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Reshuffle") }
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        if (sharedPinInput.length >= 4) {
                                            if (pinConfigured) {
                                                val check = ParentCommandEngine.verifyLocalParentPinWithGuard(context, sharedPinInput)
                                                if (!check.authorized) {
                                                    statusMessage = check.message
                                                    return@launch
                                                }
                                            }
                                            ParentCommandEngine.setLocalParentPin(context, sharedPinInput)
                                            pinConfigured = true
                                            val (plainCodes, entities) = TotpEngine.generateRecoveryCodes(6)
                                            withContext(Dispatchers.IO) {
                                                dao.clearRecoveryCodes()
                                                dao.insertRecoveryCodes(entities)
                                            }
                                            quickPinRecoveryCodes = plainCodes
                                        } else if (!pinConfigured) {
                                            statusMessage = "Enter at least 4 digits for the Quick PIN."
                                            return@launch
                                        }
                                        withContext(Dispatchers.IO) {
                                            GameLockoutCoordinator.activateSharedDeviceDefaults(context, includeSpotify, includeYoutube)
                                        }
                                        totpInput = sharedPinInput
                                        unlockedUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + 240_000L
                                        sharedPinInput = ""
                                        statusMessage = "Shared Phone Mode active (Games${if (includeYoutube) " + YouTube" else ""}${if (includeSpotify) " + Spotify" else ""} & Night Quiet locked)."
                                        refreshState()
                                    }
                                }) {
                                    Text(if (pinConfigured) "Activate Shared Mode" else "Set PIN & Activate")
                                }
                                if (pinConfigured) {
                                    OutlinedButton(onClick = {
                                        val check = ParentCommandEngine.verifyLocalParentPinWithGuard(context, sharedPinInput)
                                        if (check.authorized) {
                                            ParentCommandEngine.clearLocalParentPin(context)
                                            pinConfigured = false
                                            sharedPinInput = ""
                                            unlockedUntilElapsedMs = 0L
                                            statusMessage = "Quick PIN cleared."
                                        } else {
                                            statusMessage = check.message
                                        }
                                    }) { Text("Clear PIN") }
                                }
                            }
                            if (pinConfigured) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            val (plainCodes, entities) = TotpEngine.generateRecoveryCodes(6)
                                            withContext(Dispatchers.IO) {
                                                dao.clearRecoveryCodes()
                                                dao.insertRecoveryCodes(entities)
                                            }
                                            quickPinRecoveryCodes = plainCodes
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Generate 1-Tap Emergency Recovery Codes") }
                            }
                            if (quickPinRecoveryCodes.isNotEmpty()) {
                                Text(
                                    text = "Save these single-use Emergency Recovery Codes:\n${quickPinRecoveryCodes.joinToString("  •  ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }

            // TAB 1: GAMES
            1 -> {
                item {
                    OutlinedTextField(
                        value = gameSearch,
                        onValueChange = { gameSearch = it },
                        label = { Text("Filter detected games") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = manualPkgInput,
                            onValueChange = { manualPkgInput = it },
                            label = { Text("Add app package") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            val pkg = manualPkgInput.trim()
                            if (pkg.isNotEmpty()) {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, pkg, true)
                                    }
                                    manualPkgInput = ""
                                    statusMessage = "Added $pkg (if non-protected)."
                                    refreshState()
                                }
                            }
                        }) { Text("Add") }
                    }
                }
                val filteredGames = discoveredGames.filter {
                    gameSearch.isBlank() || it.label.contains(gameSearch, ignoreCase = true) || it.packageName.contains(gameSearch, ignoreCase = true)
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    filteredGames.forEach { g ->
                                        GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, g.packageName, true)
                                    }
                                }
                                statusMessage = "Included ${filteredGames.size} games."
                                refreshState()
                            }
                        }) { Text("Select All (${filteredGames.size})") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    filteredGames.forEach { g ->
                                        GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, g.packageName, false)
                                    }
                                }
                                statusMessage = "Excluded ${filteredGames.size} games."
                                refreshState()
                            }
                        }) { Text("Clear All") }
                    }
                }
                items(filteredGames, key = { it.packageName }) { game ->
                    GroupedSection {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(game.label, fontWeight = FontWeight.Medium)
                                val sub = if (game.classification == GameClassification.PWA_HEURISTIC_CANDIDATE) {
                                    "${game.packageName} • WebAPK/Instant Game (tap to confirm)"
                                } else game.packageName
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = game.includedInPool,
                                onCheckedChange = { include ->
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, game.packageName, include)
                                        }
                                        refreshState()
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // TAB 2: SCHEDULES & RULES
            2 -> {
                item {
                    GroupedSection(title = "Focus Schedules") {
                            var sleepLabel by remember { mutableStateOf(GameLockoutCoordinator.sleepSchedule.name) }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(sleepLabel)
                                Switch(checked = sleepEnabled, onCheckedChange = {
                                    sleepEnabled = it
                                    GameLockoutCoordinator.setScheduleEnabled(context, "sleep", it)
                                })
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                listOf(
                                    Triple("22:00–06:30", 22 * 60, 6 * 60 + 30),
                                    Triple("22:30–06:30", 22 * 60 + 30, 6 * 60 + 30),
                                    Triple("23:00–07:00", 23 * 60, 7 * 60)
                                ).forEach { (lbl, startMin, endMin) ->
                                    FilterChip(
                                        selected = GameLockoutCoordinator.sleepSchedule.startMinuteOfDay == startMin &&
                                            GameLockoutCoordinator.sleepSchedule.endMinuteOfDay == endMin,
                                        onClick = {
                                            GameLockoutCoordinator.setSleepWindow(context, startMin, endMin)
                                            sleepLabel = GameLockoutCoordinator.sleepSchedule.name
                                        },
                                        label = { Text(lbl, maxLines = 1) }
                                    )
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Study Lockout (09:00–12:00)")
                                Switch(checked = studyEnabled, onCheckedChange = {
                                    studyEnabled = it
                                    GameLockoutCoordinator.setScheduleEnabled(context, "study", it)
                                })
                            }
                    }
                }
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Create Custom Rule", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = customRuleName,
                                    onValueChange = { customRuleName = it },
                                    label = { Text("Rule Name") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = customRuleMins,
                                    onValueChange = { customRuleMins = it.filter { ch -> ch.isDigit() } },
                                    label = { Text("Min/day") },
                                    singleLine = true,
                                    modifier = Modifier.weight(0.5f)
                                )
                                Button(onClick = {
                                    val mins = customRuleMins.toIntOrNull() ?: 30
                                    scope.launch {
                                        withContext(Dispatchers.IO) { GameLockoutCoordinator.createCustomRule(context, customRuleName, mins) }
                                        customRuleName = ""
                                        statusMessage = "Created rule ($mins m/day)."
                                        refreshState()
                                    }
                                }) { Text("Create") }
                            }
                        }
                    }
                }
                items(rules, key = { it.ruleId }) { rule ->
                    val usage = usages.firstOrNull { it.ruleId == rule.ruleId && it.packageName == LockPolicyEngine.UNION_PACKAGE }
                    var expandedRuleApps by remember(rule.ruleId) { mutableStateOf(false) }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(rule.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "Used: ${(usage?.usedMs ?: 0L) / 60_000L} / ${rule.dailyBudgetMs / 60_000L} min • Reset ${rule.resetHour}:00",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                Switch(
                                    checked = rule.enabled,
                                    onCheckedChange = { on ->
                                        scope.launch {
                                            if (!on && (ParentCommandEngine.hasLocalParentPin(context) || withContext(Dispatchers.IO) { dao.getTotpConfig()?.enabled == true })) {
                                                val ok = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (!ok.authorized) {
                                                    statusMessage = "Enter Quick PIN or TOTP in Guard tab to disable ${rule.name}."
                                                    return@launch
                                                }
                                            }
                                            withContext(Dispatchers.IO) {
                                                dao.upsertRule(rule.copy(enabled = on, updatedAtUtc = System.currentTimeMillis()))
                                            }
                                            refreshState()
                                        }
                                    }
                                )
                            }
                            if (rule.ruleId != GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { expandedRuleApps = !expandedRuleApps }) {
                                        Text(if (expandedRuleApps) "Hide Apps" else "Pick Apps")
                                    }
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            if (ParentCommandEngine.hasLocalParentPin(context) || withContext(Dispatchers.IO) { dao.getTotpConfig()?.enabled == true }) {
                                                val ok = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (!ok.authorized) {
                                                    statusMessage = "Enter Quick PIN or TOTP in Guard tab to delete ${rule.name}."
                                                    return@launch
                                                }
                                            }
                                            withContext(Dispatchers.IO) { dao.deleteCustomRuleWithMembers(rule.ruleId) }
                                            statusMessage = "Deleted rule ${rule.name}."
                                            refreshState()
                                        }
                                    }) { Text("Delete") }
                                }
                                if (expandedRuleApps && discoveredGames.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        discoveredGames.take(8).forEach { app ->
                                            FilterChip(
                                                selected = false,
                                                onClick = {
                                                    scope.launch {
                                                        withContext(Dispatchers.IO) {
                                                            GameLockoutCoordinator.setAppPoolMembership(context, rule.ruleId, app.packageName, included = true)
                                                        }
                                                        statusMessage = "Added ${app.label} to ${rule.name}."
                                                        refreshState()
                                                    }
                                                },
                                                label = { Text("+ ${app.label}") }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                item {
                    var grayscaleWindDown by remember { mutableStateOf(false) }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Focus Sprints, Wind-Down & Earn Time", fontWeight = FontWeight.SemiBold)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Grayscale Wind-Down")
                                    Text(
                                        "Desaturates display via Device Owner or Root/Shizuku.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = grayscaleWindDown,
                                    onCheckedChange = { on ->
                                        scope.launch(Dispatchers.IO) {
                                            val ok = DeviceOwnerEnforcer.setGrayscaleWindDown(context, on)
                                            withContext(Dispatchers.Main) {
                                                grayscaleWindDown = if (ok) on else grayscaleWindDown
                                                statusMessage = if (ok) "Grayscale Wind-Down ${if (on) "ON" else "OFF"}." else "Requires Device Owner, Root, or Shizuku."
                                            }
                                        }
                                    }
                                )
                            }
                            Text("Study Sprint Allowlist (pauses distracting apps):", style = MaterialTheme.typography.bodySmall)
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(25, 45, 60).forEach { sprintMin ->
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val applied = withContext(Dispatchers.IO) {
                                                    GameLockoutCoordinator.startStudySprint(context, sprintMin)
                                                }
                                                statusMessage = "Study Sprint active for ${applied}m."
                                                refreshState()
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("${sprintMin}m", maxLines = 1) }
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { GameLockoutCoordinator.stopStudySprint(context) }
                                            statusMessage = "Study Sprint stopped."
                                            refreshState()
                                        }
                                    }
                                ) { Text("Stop") }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            val authRequired = ParentCommandEngine.hasLocalParentPin(context) ||
                                                withContext(Dispatchers.IO) { dao.getTotpConfig()?.enabled == true }
                                            if (authRequired) {
                                                val ok = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (!ok.authorized) {
                                                    statusMessage = "Enter Quick PIN or TOTP in Guard tab to award Earn Time."
                                                    return@launch
                                                }
                                            }
                                            withContext(Dispatchers.IO) {
                                                GameLockoutCoordinator.grantEarnedTimeMinutes(context, 15, "chore_or_study")
                                            }
                                            statusMessage = "Awarded +15m Earn Time credit."
                                            refreshState()
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Earn Time +15m") }
                                OutlinedButton(
                                    onClick = {
                                        val b = ParentCommandEngine.getPairedSecretBase32(context)
                                        if (b == null) {
                                            statusMessage = "Pair a Primary/Household phone first to sign TapBlok check-in QR."
                                        } else {
                                            generatedCommandToken = ParentCommandEngine.signCommand(
                                                TotpEngine.decodeBase32(b),
                                                ParentCommandType.LOCK_NOW,
                                                GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                0,
                                                ParentCommandEngine.nextParentSequence(context),
                                                TrustedTimeClock.now().trustedUtcMs
                                            ).toTokenString()
                                            statusMessage = "Household TapBlok Check-In QR ready in Family tab."
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("TapBlok QR") }
                            }
                        }
                    }
                }
            }

            // TAB 3: SECURITY, TOTP & RECOVERY
            3 -> {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Second-Device Lock (TOTP)", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(
                                value = totpInput,
                                onValueChange = { totpInput = it },
                                label = { Text("6-digit code or Recovery Code") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            val secret = TotpEngine.generateSecretBytes(20)
                                            val b32 = TotpEngine.encodeBase32(secret)
                                            val (enc, iv) = TotpEngine.wrapSecretWithKeystore(secret)
                                            val (plainCodes, entities) = TotpEngine.generateRecoveryCodes(6)
                                            dao.clearRecoveryCodes()
                                            dao.insertRecoveryCodes(entities)
                                            dao.upsertTotpConfig(
                                                TotpConfigEntity(
                                                    1, true, false, "SHA1", 6, 30, TotpEngine.KEYSTORE_ALIAS, enc, iv, -1L, 0, 0L, System.currentTimeMillis()
                                                )
                                            )
                                            setupSecretBase32 = b32
                                            setupRecoveryCodes = plainCodes
                                        }
                                        statusMessage = "TOTP enabled! Save secret & recovery codes on your second device."
                                        refreshState()
                                    }
                                }) { Text(if (totpConfig?.enabled == true) "Rotate Lock" else "Enable Lock") }

                                if (totpConfig?.enabled == true) {
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { totpConfig?.let { dao.upsertTotpConfig(it.copy(partnerMode = !it.partnerMode)) } }
                                            setupSecretBase32 = null
                                            refreshState()
                                        }
                                    }) { Text(if (partnerMode) "Partner: ON" else "Partner: OFF") }
                                }
                            }

                            if (!partnerMode && setupSecretBase32 != null) {
                                val otpUri = TotpEngine.buildOtpAuthUri("User", "OmniMonitor", setupSecretBase32!!)
                                Text("Secret: $setupSecretBase32", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Text("Recovery: ${setupRecoveryCodes.joinToString(", ")}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("OmniMonitor TOTP URI", otpUri))
                                        statusMessage = "Copied otpauth:// URI."
                                    }) { Text("Copy URI") }
                                    OutlinedButton(onClick = {
                                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(otpUri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                            .onFailure { statusMessage = "No authenticator app found." }
                                    }) { Text("Open Auth App") }
                                }
                            }

                            if (!isChildLocked) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                            val challenge = withContext(Dispatchers.IO) {
                                                TotpVerificationService.verifyWithPinOrTotp(context, dao, totpInput, nowUtc, SystemClock.elapsedRealtime())
                                            }
                                            if (challenge.authorized) {
                                                withContext(Dispatchers.IO) {
                                                    dao.upsertTimer(TimedPassAndFriction.createTimedPass(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, 15, nowUtc, "runtime"))
                                                    GameLockoutCoordinator.releaseAllLocks(context)
                                                }
                                                statusMessage = "15-min pass active."
                                            } else {
                                                statusMessage = challenge.message
                                            }
                                        }
                                    }) { Text("15m Pass") }
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                            val challenge = withContext(Dispatchers.IO) {
                                                TotpVerificationService.verifyWithPinOrTotp(context, dao, totpInput, nowUtc, SystemClock.elapsedRealtime())
                                            }
                                            if (challenge.authorized) {
                                                withContext(Dispatchers.IO) {
                                                    dao.upsertTimer(TimedPassAndFriction.createBreakGlassTimer(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, nowUtc, "runtime"))
                                                    GameLockoutCoordinator.releaseAllLocks(context)
                                                }
                                                statusMessage = "24h Break-Glass started."
                                            } else {
                                                statusMessage = "PIN/TOTP required for 24h Break-Glass: ${challenge.message}"
                                            }
                                        }
                                    }) { Text("24h Break-Glass") }
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            val csv = PartnerDigestExporter.exportPrivacyMinimalCsv(rules, usages, events)
                                            val outFile = withContext(Dispatchers.IO) {
                                                java.io.File(context.filesDir, "omnimonitor_digest_${System.currentTimeMillis()}.csv").apply {
                                                    writeText(csv)
                                                }
                                            }
                                            ShareLinkUtils.shareTokenLink(context, "OmniMonitor Digest (${outFile.name})", csv.take(2000))
                                            statusMessage = "Saved Digest CSV (${csv.lines().size - 1} rows) to ${outFile.name}."
                                        }
                                    }) { Text("Digest CSV") }
                                }
                            }
                        }
                    }
                }

                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!isChildLocked) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Practice Mode (No Real Lock)")
                                    Switch(checked = drillMode, onCheckedChange = {
                                        drillMode = it
                                        GameLockoutCoordinator.drillModeEnabled = it
                                    })
                                }
                            }
                            if (healthStatus != null && healthStatus!!.protectionDegraded) {
                                Text("Degraded: ${healthStatus!!.degradedReasons.joinToString()}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            if (isFocusFirstMode) {
                                OutlinedButton(
                                    onClick = { showTechDiagnostics = !showTechDiagnostics },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (showTechDiagnostics) "Technical & Diagnostics ▴" else "Technical & Diagnostics ▾")
                                }
                            }
                            if (showTechDiagnostics) {
                                if (healthStatus != null) {
                                    Text("Privileged T2: ${PrivilegedShellExecutor.modeLabel()}", style = MaterialTheme.typography.bodySmall)
                                }
                                OutlinedButton(onClick = { showAdbSheet = !showAdbSheet }) {
                                    Text(if (showAdbSheet) "Hide ADB Recovery" else "ADB Emergency Recovery")
                                }
                                if (showAdbSheet) {
                                    Text("adb shell pm unsuspend --user 0 <package>", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                    Text("adb shell cmd appops set --uid <uid> PICTURE_IN_PICTURE allow", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }

            // TAB 4: FAMILY (ADULT / CHILD 2-PHONE CONTROL & DEVICE OWNER)
            else -> {
                item {
                    var confirmChildSwitch by remember { mutableStateOf(false) }
                    if (confirmChildSwitch) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { confirmChildSwitch = false },
                            title = { Text("Switch to Two Phones (Personal)?") },
                            text = {
                                Text("This hides full telemetry tabs and activates Focus Guard limits. You will need your Primary Phone TOTP, Quick PIN, or Recovery Code to switch back.")
                            },
                            confirmButton = {
                                Button(onClick = {
                                    confirmChildSwitch = false
                                    scope.launch {
                                        deviceRole = DeviceRole.CHILD_MANAGED
                                        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
                                        withContext(Dispatchers.IO) {
                                            GameLockoutCoordinator.activateChildProtectionDefaults(context)
                                        }
                                        GameLockoutCoordinator.startEnforcementService(context)
                                        statusMessage = "Device role set to Two Phones (Personal)."
                                    }
                                }) { Text("Confirm") }
                            },
                            dismissButton = {
                                TextButton(onClick = { confirmChildSwitch = false }) { Text("Cancel") }
                            }
                        )
                    }
                    GroupedSection(title = "2-Phone Setup (Primary ↔ Personal)") {
                            OutlinedButton(
                                onClick = onOpenDevices,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Open Devices & Fleet Hub") }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                DeviceRole.entries.forEach { role ->
                                    if (!isOwner || role == DeviceRole.CHILD_MANAGED) {
                                        FilterChip(
                                            selected = effectiveRole == role,
                                            onClick = {
                                                scope.launch {
                                                    if (role == DeviceRole.CHILD_MANAGED && deviceRole != DeviceRole.CHILD_MANAGED) {
                                                        val hasUnlockPath = (totpConfig?.enabled == true) ||
                                                            ParentCommandEngine.hasLocalParentPin(context) ||
                                                            ParentCommandEngine.getPairedSecretBase32(context) != null
                                                        if (!hasUnlockPath) {
                                                            statusMessage = "Set up a Quick PIN, TOTP, or Primary Pairing before switching to Personal mode."
                                                            return@launch
                                                        }
                                                        confirmChildSwitch = true
                                                        return@launch
                                                    }
                                                    val authOk = if (deviceRole == DeviceRole.CHILD_MANAGED && role != DeviceRole.CHILD_MANAGED) {
                                                        withContext(Dispatchers.IO) {
                                                            TotpVerificationService.verifyWithPinOrTotp(
                                                                context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                                                            ).authorized
                                                        }
                                                    } else true
                                                    if (ChildModePolicy.canSwitchRole(deviceRole, role, isOwner, authOk)) {
                                                        deviceRole = role
                                                        ParentCommandEngine.setRole(context, role)
                                                        statusMessage = "Device role set to ${role.name}."
                                                    } else {
                                                        statusMessage = "Changing mode requires Primary Phone code or Quick PIN in Guard tab."
                                                    }
                                                }
                                            },
                                            label = {
                                                Text(
                                                    when (role) {
                                                        DeviceRole.STANDALONE -> "Just Me"
                                                        DeviceRole.ADULT_PARENT -> "Two Phones (Primary)"
                                                        DeviceRole.CHILD_MANAGED -> "Two Phones (Personal)"
                                                    }
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = pairedSecretInput,
                                onValueChange = { pairedSecretInput = it },
                                label = { Text("Shared Pairing Secret (Base32)") },
                                readOnly = true,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    autoSetChildAfterScan = false
                                    showQrScanner = true
                                }) { Text("Scan QR") }
                                OutlinedButton(onClick = {
                                    autoSetChildAfterScan = true
                                    showQrScanner = true
                                }) { Text("Scan & Join") }
                                OutlinedButton(onClick = {
                                    val generated = TotpEngine.encodeBase32(TotpEngine.generateSecretBytes(20))
                                    pairedSecretInput = generated
                                    ParentCommandEngine.setPairedSecretBase32(context, generated)
                                    statusMessage = "Generated shared pairing secret. Tap '2-Min Pair Code' below to show QR."
                                }) { Text("New Secret") }
                            }
                    }
                }

                if (deviceRole == DeviceRole.ADULT_PARENT) {
                    item {
                        GroupedSection(title = "Primary Phone Console") {
                                if (scannedChildRequest != null) {
                                    StatusPill(
                                        text = "Time request: +${scannedChildRequest!!.requestedMinutes}m — ${scannedChildRequest!!.reason}",
                                        tone = StatusTone.INFO
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@Button
                                            val mins = scannedChildRequest!!.requestedMinutes
                                            val tok = ParentCommandEngine.signCommand(
                                                TotpEngine.decodeBase32(b),
                                                ParentCommandType.GRANT_PASS,
                                                GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                mins,
                                                ParentCommandEngine.nextParentSequence(context),
                                                TrustedTimeClock.now().trustedUtcMs
                                            ).toTokenString()
                                            generatedCommandToken = tok
                                            P2pSyncQueue.enqueue(context, tok)
                                            ParentCommandEngine.clearPendingChildRequest(context)
                                            WifiP2pSyncManager.triggerImmediateFlush(context)
                                            scannedChildRequest = null
                                            statusMessage = "Approved +${mins}m (sent over Wi-Fi & QR ready)."
                                        }) { Text("Approve +${scannedChildRequest!!.requestedMinutes}m") }
                                        OutlinedButton(onClick = {
                                            val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@OutlinedButton
                                            val tok = ParentCommandEngine.signCommand(
                                                TotpEngine.decodeBase32(b),
                                                ParentCommandType.GRANT_PASS,
                                                GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                5,
                                                ParentCommandEngine.nextParentSequence(context),
                                                TrustedTimeClock.now().trustedUtcMs
                                            ).toTokenString()
                                            generatedCommandToken = tok
                                            P2pSyncQueue.enqueue(context, tok)
                                            ParentCommandEngine.clearPendingChildRequest(context)
                                            WifiP2pSyncManager.triggerImmediateFlush(context)
                                            scannedChildRequest = null
                                            statusMessage = "Counter-offered +5m wrap-up pass (sent over Wi-Fi & QR ready)."
                                        }) { Text("Counter +5m") }
                                        OutlinedButton(onClick = {
                                            ParentCommandEngine.clearPendingChildRequest(context)
                                            scannedChildRequest = null
                                            statusMessage = "Deferred request — talk later."
                                        }) { Text("Later") }
                                    }
                                }
                                val b32 = ParentCommandEngine.getPairedSecretBase32(context)
                                if (!b32.isNullOrBlank()) {
                                    var otpTickSec by remember { mutableStateOf(TrustedTimeClock.now().trustedUtcMs / 1000L) }
                                    LaunchedEffect(b32) {
                                        while (true) {
                                            otpTickSec = TrustedTimeClock.now().trustedUtcMs / 1000L
                                            kotlinx.coroutines.delay(1_000L)
                                        }
                                    }
                                    val liveOtp = TotpEngine.generateCodeAtTime(TotpEngine.decodeBase32(b32), otpTickSec)
                                    val remSec = (30 - (otpTickSec % 30)).toInt()
                                    val formattedOtp = if (liveOtp.length == 6) "${liveOtp.substring(0, 3)} ${liveOtp.substring(3)}" else liveOtp
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Pass Code: $formattedOtp", style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                                        StatusPill(text = "${remSec}s", tone = if (remSec <= 5) StatusTone.WARNING else StatusTone.INFO)
                                    }
                                    LinearProgressIndicator(
                                        progress = { remSec / 30f },
                                        modifier = Modifier.fillMaxWidth().height(4.dp)
                                    )
                                } else {
                                    Text("Save a shared pairing secret above first.", style = MaterialTheme.typography.bodySmall)
                                }
                                Text("Grant Extra Time (1 Tap — Wi-Fi + QR):", fontWeight = FontWeight.Medium)
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf(5, 15, 30, 60).forEach { mins ->
                                        OutlinedButton(
                                            onClick = {
                                                val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@OutlinedButton
                                                val tok = ParentCommandEngine.signCommand(
                                                    TotpEngine.decodeBase32(b),
                                                    ParentCommandType.GRANT_PASS,
                                                    GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                    mins,
                                                    ParentCommandEngine.nextParentSequence(context),
                                                    TrustedTimeClock.now().trustedUtcMs
                                                ).toTokenString()
                                                generatedCommandToken = tok
                                                P2pSyncQueue.enqueue(context, tok)
                                                WifiP2pSyncManager.triggerImmediateFlush(context)
                                                statusMessage = "+${mins}m pass sent over Wi-Fi (QR also ready below)."
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("+${mins}m", maxLines = 1) }
                                    }
                                }
                                var showMoreControls by remember { mutableStateOf(false) }
                                TextButton(onClick = { showMoreControls = !showMoreControls }) {
                                    Text(if (showMoreControls) "Hide extra controls ▴" else "More controls (Daily Cap, Lock Now, Unlock All) ▾")
                                }
                                if (showMoreControls) {
                                    Text("Set Paired Daily Cap:", fontWeight = FontWeight.Medium)
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(30, 60, 90, 120).forEach { capMins ->
                                            OutlinedButton(
                                                onClick = {
                                                    val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@OutlinedButton
                                                    val tok = ParentCommandEngine.signCommand(
                                                        TotpEngine.decodeBase32(b),
                                                        ParentCommandType.SET_BUDGET,
                                                        GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                        capMins,
                                                        ParentCommandEngine.nextParentSequence(context),
                                                        TrustedTimeClock.now().trustedUtcMs
                                                    ).toTokenString()
                                                    generatedCommandToken = tok
                                                    P2pSyncQueue.enqueue(context, tok)
                                                    statusMessage = "Set ${capMins}m/day cap (Wi-Fi queued + QR below)."
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("${capMins}m", maxLines = 1) }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@Button
                                            val tok = ParentCommandEngine.signCommand(
                                                TotpEngine.decodeBase32(b),
                                                ParentCommandType.LOCK_NOW,
                                                GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                0,
                                                ParentCommandEngine.nextParentSequence(context),
                                                TrustedTimeClock.now().trustedUtcMs
                                            ).toTokenString()
                                            generatedCommandToken = tok
                                            P2pSyncQueue.enqueue(context, tok)
                                        }) { Text("Lock Now") }
                                        OutlinedButton(onClick = {
                                            val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@OutlinedButton
                                            val tok = ParentCommandEngine.signCommand(
                                                TotpEngine.decodeBase32(b),
                                                ParentCommandType.UNLOCK_ALL,
                                                GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                0,
                                                ParentCommandEngine.nextParentSequence(context),
                                                TrustedTimeClock.now().trustedUtcMs
                                            ).toTokenString()
                                            generatedCommandToken = tok
                                            P2pSyncQueue.enqueue(context, tok)
                                        }) { Text("Unlock All") }
                                    }
                                }
                                if (generatedCommandToken != null) {
                                    QrCodeCard(
                                        payload = generatedCommandToken!!,
                                        label = "Scan on paired phone",
                                        sizeDp = 160.dp
                                    )
                                    Text(generatedCommandToken!!, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            ShareLinkUtils.shareTokenLink(context, "OmniMonitor Family Pass", generatedCommandToken!!)
                                        }) { Text("Share Link") }
                                        OutlinedButton(onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cm.setPrimaryClip(ClipData.newPlainText("OmniMonitor Command", generatedCommandToken))
                                            statusMessage = "Copied signed command token."
                                        }) { Text("Copy Token") }
                                    }
                                }
                        }
                    }

                    item {
                        val pairedStat = ParentCommandEngine.getLastChildStatusSummary(context)
                        val pairedAgeMin = ParentCommandEngine.getLastChildStatusAgeMinutes(context, TrustedTimeClock.now().trustedUtcMs)
                        val pairedApps = ParentCommandEngine.getLastRestrictedApps(context)
                        GroupedSection(title = "Paired Phone • Restricted Apps & Usage") {
                            if (pairedAgeMin != null) {
                                StatusPill(
                                    text = if (pairedAgeMin >= 30L) {
                                        "Sync paused (${pairedAgeMin}m ago) — battery saver, offline, or guard stopped"
                                    } else {
                                        "Guard active (${pairedAgeMin}m ago)"
                                    },
                                    tone = if (pairedAgeMin >= 30L) StatusTone.WARNING else StatusTone.GOOD
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = pairedStat ?: "Sync over Wi-Fi or scan Status QR from paired phone",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(onClick = { showQrScanner = true }) { Text("Scan Status") }
                            }
                            if (pairedApps.isEmpty()) {
                                Text(
                                    text = "No restricted apps synced yet.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text(
                                    text = "Restricted (${pairedApps.size}): ${pairedApps.joinToString(", ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                item {
                    var agreement by remember { mutableStateOf(FamilyTrustAndPairing.loadAgreement(context)) }
                    var pairingOffer by remember { mutableStateOf<ExpiringPairingOffer?>(null) }
                    var p2pStatus by remember { mutableStateOf("Idle — offline QR/token ready") }
                    val p2pMgr = remember { WifiP2pSyncManager(context) }
                    DisposableEffect(Unit) {
                        onDispose { p2pMgr.stopDiscovery() }
                    }
                    GroupedSection(title = "Family Agreement, Pairing & Wi-Fi P2P") {
                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                        val checkInDue = FamilyTrustAndPairing.isMonthlyCheckInDue(agreement.lastReviewedUtc, nowUtc)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Trust Ladder: ${agreement.trustTier.label}", fontWeight = FontWeight.SemiBold)
                            StatusPill(
                                text = if (checkInDue) "Check-in Due" else FamilyTrustAndPairing.formatFreshness(agreement.lastSyncedUtc, nowUtc),
                                tone = if (checkInDue) StatusTone.WARNING else StatusTone.GOOD
                            )
                        }
                        Text(agreement.trustTier.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TrustTier.entries.forEach { tier ->
                                FilterChip(
                                    selected = agreement.trustTier == tier,
                                    onClick = {
                                        val updated = agreement.copy(trustTier = tier, lastReviewedUtc = nowUtc)
                                        agreement = updated
                                        FamilyTrustAndPairing.saveAgreement(context, updated)
                                    },
                                    label = { Text(tier.label) }
                                )
                            }
                        }
                        Text(
                            "Parent Pledge: \"${agreement.parentPledge}\"",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val dormancyOk = remember { GuestVisitManager.isDormancyExempt(context) }
                        if (!dormancyOk) {
                            Text(
                                "Readiness note: Disable Battery Optimization / App Hibernation so long-term limits stay active.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (effectiveRole == DeviceRole.ADULT_PARENT) {
                            Text("1-Tap Guest YouTube Visit (No Minute Math)", fontWeight = FontWeight.SemiBold)
                            val dispatchGuest: (Int) -> Unit = { mins ->
                                val secretB32 = ParentCommandEngine.getPairedSecretBase32(context)
                                if (secretB32.isNullOrBlank()) {
                                    statusMessage = "Pair with the other phone first."
                                } else {
                                    val nowUtcCmd = TrustedTimeClock.now().trustedUtcMs
                                    val seq = ParentCommandEngine.nextParentSequence(context)
                                    val signed = ParentCommandEngine.signCommand(
                                        secretBytes = TotpEngine.decodeBase32(secretB32),
                                        type = ParentCommandType.START_GUEST_VISIT,
                                        ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                        valueMinutes = mins,
                                        sequence = seq,
                                        issuedAtUtc = nowUtcCmd,
                                        ttlMs = 60 * 60_000L
                                    )
                                    val tok = signed.toTokenString()
                                    generatedCommandToken = tok
                                    P2pSyncQueue.enqueue(context, tok)
                                    WifiP2pSyncManager.triggerImmediateFlush(context)
                                    statusMessage = "Guest Visit (${mins}m) QR & sync queued."
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = {
                                    val nowZ = java.time.ZonedDateTime.now()
                                    val target22 = nowZ.withHour(22).withMinute(0).withSecond(0)
                                    val end = if (target22.isAfter(nowZ)) target22 else target22.plusDays(1)
                                    val mins = java.time.Duration.between(nowZ, end).toMinutes().toInt().coerceAtLeast(30)
                                    dispatchGuest(mins)
                                }) { Text("Today 22:00") }
                                OutlinedButton(onClick = { dispatchGuest(24 * 60) }) { Text("Tomorrow") }
                                OutlinedButton(onClick = { dispatchGuest(48 * 60) }) { Text("Weekend") }
                                OutlinedButton(onClick = { dispatchGuest(7 * 24 * 60) }) { Text("7 Days") }
                                OutlinedButton(onClick = {
                                    val secretB32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return@OutlinedButton
                                    val nowUtcCmd = TrustedTimeClock.now().trustedUtcMs
                                    val seq = ParentCommandEngine.nextParentSequence(context)
                                    val tok = ParentCommandEngine.signCommand(
                                        TotpEngine.decodeBase32(secretB32),
                                        ParentCommandType.END_GUEST_VISIT,
                                        GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                        0,
                                        seq,
                                        nowUtcCmd,
                                        60 * 60_000L
                                    ).toTokenString()
                                    generatedCommandToken = tok
                                    P2pSyncQueue.enqueue(context, tok)
                                    WifiP2pSyncManager.triggerImmediateFlush(context)
                                    statusMessage = "End Guest Visit queued."
                                }) { Text("End Visit") }
                            }
                        }
                        val bleMgr = remember { BleP2pSyncManager(context) }
                        val blePermLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                            androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
                        ) { grants ->
                            if (grants.values.all { it }) {
                                bleMgr.startSyncSession(lowLatency = true, onStatus = { msg -> statusMessage = msg })
                                p2pStatus = "BLE & Wi-Fi sync active"
                            } else {
                                p2pStatus = "BLE permission denied — Wi-Fi & QR still ready"
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                val sec = ParentCommandEngine.getPairedSecretBase32(context)
                                    ?: TotpEngine.encodeBase32(TotpEngine.generateSecretBytes(20)).also {
                                        pairedSecretInput = it
                                        ParentCommandEngine.setPairedSecretBase32(context, it)
                                    }
                                pairingOffer = FamilyTrustAndPairing.createExpiringPairingOffer(
                                    ParentCommandEngine.getPairId(context),
                                    sec,
                                    TrustedTimeClock.now().trustedUtcMs,
                                    WifiP2pSyncManager.getOrCreateLocalCertFingerprintSha256Hex()
                                )
                            }) { Text("2-Min Pair Code") }
                            OutlinedButton(onClick = {
                                p2pMgr.startSyncSession(
                                    onState = { _, msg -> p2pStatus = msg },
                                    onStatusUpdated = { msg ->
                                        statusMessage = msg
                                        scope.launch { refreshState() }
                                    }
                                )
                                if (bleMgr.hasBlePermissions()) {
                                    bleMgr.startSyncSession(lowLatency = true, onStatus = { msg -> statusMessage = msg })
                                } else {
                                    blePermLauncher.launch(BleP2pSyncManager.requiredPermissions())
                                }
                            }) { Text("Wi-Fi / BLE Sync") }
                        }
                        var relayEnabled by remember { mutableStateOf(RemoteRelayClient.isEnabled(context)) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Away-from-Home Sync (Encrypted Relay)", style = MaterialTheme.typography.bodySmall)
                            Switch(
                                checked = relayEnabled,
                                onCheckedChange = { on ->
                                    RemoteRelayClient.setEnabled(context, on)
                                    relayEnabled = on
                                    statusMessage = if (on) "Encrypted away-from-home relay enabled." else "Local Wi-Fi / BLE / QR only."
                                }
                            )
                        }
                        Text(
                            text = "Hard Lock (Device Owner, optional): adb shell dpm set-device-owner ${context.packageName}/.feature.lockout.OmniDeviceAdminReceiver (then turn Developer Options OFF).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (pairingOffer != null) {
                            var pairRemSec by remember(pairingOffer) {
                                mutableIntStateOf(((pairingOffer!!.expiresAtUtc - TrustedTimeClock.now().trustedUtcMs) / 1000L).toInt().coerceAtLeast(0))
                            }
                            LaunchedEffect(pairingOffer) {
                                while (pairRemSec > 0) {
                                    kotlinx.coroutines.delay(1_000L)
                                    pairRemSec = ((pairingOffer!!.expiresAtUtc - TrustedTimeClock.now().trustedUtcMs) / 1000L).toInt().coerceAtLeast(0)
                                }
                            }
                            val pairCountdownLabel = if (pairRemSec > 0) {
                                "Expires in ${pairRemSec / 60}m ${pairRemSec % 60}s"
                            } else {
                                "Expired — tap 2-Min Pair Code to refresh"
                            }
                            if (pairRemSec > 0) {
                                QrCodeCard(
                                    payload = pairingOffer!!.qrPayload,
                                    label = "Scan on second phone ($pairCountdownLabel)",
                                    sizeDp = 170.dp
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "6-Digit Pair PIN: ${pairingOffer!!.pin6Digit}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontFamily = FontFamily.Monospace
                                )
                                StatusPill(
                                    text = pairCountdownLabel,
                                    tone = if (pairRemSec > 15) StatusTone.GOOD else StatusTone.WARNING
                                )
                            }
                        }
                        Text("P2P Status: $p2pStatus", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                if (deviceRole == DeviceRole.CHILD_MANAGED) {
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Device Protection", fontWeight = FontWeight.SemiBold)
                                OutlinedTextField(
                                    value = commandTokenInput,
                                    onValueChange = { commandTokenInput = it },
                                    label = { Text("Paste Signed Primary Phone Token") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(onClick = {
                                    scope.launch {
                                        statusMessage = withContext(Dispatchers.IO) {
                                            GameLockoutCoordinator.applySignedParentCommand(context, commandTokenInput)
                                        }
                                        commandTokenInput = ""
                                        refreshState()
                                    }
                                }) { Text("Apply Signed Token") }

                                val isOwner = DeviceOwnerEnforcer.isDeviceOwner(context)
                                Text("Device Owner (T2+ Non-Uninstallable): ${if (isOwner) "ACTIVE" else "Not provisioned"}", fontWeight = FontWeight.Medium)
                                if (isOwner) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            val ok = DeviceOwnerEnforcer.applyChildHardening(context)
                                            statusMessage = if (ok) "Applied uninstall/SafeBoot/ADB blocks." else "Failed."
                                        }) { Text("Enable Guard") }
                                        OutlinedButton(onClick = {
                                            scope.launch {
                                                val authRequired = ParentCommandEngine.hasLocalParentPin(context) ||
                                                    withContext(Dispatchers.IO) { dao.getTotpConfig()?.enabled == true }
                                                if (authRequired) {
                                                    val ok = withContext(Dispatchers.IO) {
                                                        TotpVerificationService.verifyWithPinOrTotp(
                                                            context, dao, totpInput, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                                                        )
                                                    }
                                                    if (!ok.authorized) {
                                                        statusMessage = "Enter Quick PIN or TOTP in Guard tab to release Device Owner hardening."
                                                        return@launch
                                                    }
                                                }
                                                DeviceOwnerEnforcer.releaseChildHardening(context, clearDeviceOwner = false)
                                                statusMessage = "Released Device Owner restrictions."
                                            }
                                        }) { Text("Release Hardening") }
                                    }
                                } else {
                                    Text(
                                        "Provision once via PC ADB (remove Google/Samsung accounts, Dual Apps & secondary users first):\nadb shell dpm set-device-owner ${context.packageName}/.feature.lockout.OmniDeviceAdminReceiver",
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                androidx.compose.material3.HorizontalDivider()
                                Text("Encrypted Settings & Rules Backup (.ombk)", fontWeight = FontWeight.Medium)
                                if (safeModeActive) {
                                    Text(
                                        "Safe Mode Notice: Recent crash loop detected; heavy watchers are throttled for stability.",
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                OutlinedTextField(
                                    value = backupPassphrase,
                                    onValueChange = { backupPassphrase = it },
                                    label = { Text("Backup Passphrase (6+ chars)") },
                                    singleLine = true,
                                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        if (backupPassphrase.length < 6) {
                                            statusMessage = "Enter a passphrase (6+ chars) before exporting."
                                        } else {
                                            exportBackupLauncher.launch("omniguard_backup.ombk")
                                        }
                                    }) { Text("Export .ombk") }
                                    OutlinedButton(onClick = {
                                        if (backupPassphrase.length < 6) {
                                            statusMessage = "Enter the passphrase (6+ chars) before restoring."
                                        } else {
                                            importBackupLauncher.launch(arrayOf("*/*"))
                                        }
                                    }) { Text("Restore .ombk") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
fun ChildSettingsGate(
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val isChildLocked = remember {
        ChildModePolicy.isChildRestricted(
            ParentCommandEngine.getRole(context),
            DeviceOwnerEnforcer.isDeviceOwner(context)
        )
    }
    var unlocked by remember { mutableStateOf(!isChildLocked) }
    var pinInput by remember { mutableStateOf("") }
    var pinMsg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    if (unlocked) {
        content()
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text("Protected by Focus Guard", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = pinInput,
                onValueChange = { pinInput = it },
                label = { Text("Enter Adult TOTP or Recovery Code") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (pinMsg != null) {
                Text(pinMsg!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            Button(onClick = {
                scope.launch {
                    val dao = AppDatabase.getInstance(context).lockDao()
                    val res = withContext(Dispatchers.IO) {
                        TotpVerificationService.verifyWithPinOrTotp(
                            context,
                            dao,
                            pinInput,
                            TrustedTimeClock.now().trustedUtcMs,
                            SystemClock.elapsedRealtime()
                        )
                    }
                    if (res.authorized) unlocked = true else pinMsg = res.message
                }
            }) {
                Text("Unlock Settings")
            }
            Spacer(Modifier.height(10.dp))
            var showBreakGlass by remember { mutableStateOf(false) }
            var tokenOrBgInput by remember { mutableStateOf("") }
            OutlinedButton(onClick = { showBreakGlass = !showBreakGlass }) {
                Text(if (showBreakGlass) "Hide Break-Glass / OMNI1" else "Emergency Break-Glass / OMNI1 Token")
            }
            if (showBreakGlass) {
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = tokenOrBgInput,
                    onValueChange = { tokenOrBgInput = it },
                    label = { Text("Master Break-Glass Code or OMNI1:... token") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Button(onClick = {
                    val trimmed = tokenOrBgInput.trim()
                    if (DeviceOwnerEnforcer.verifyMasterBreakGlassCode(context, trimmed)) {
                        DeviceOwnerEnforcer.releaseChildHardening(context, clearDeviceOwner = true)
                        unlocked = true
                    } else if (trimmed.startsWith("OMNI1|") || trimmed.startsWith("OMNI1:")) {
                        scope.launch {
                            val dao = AppDatabase.getInstance(context).lockDao()
                            val outcome = withContext(Dispatchers.IO) {
                                QrPairingAndCommandHandler.handleScannedPayload(
                                    context, dao, trimmed, TrustedTimeClock.now().trustedUtcMs
                                )
                            }
                            if (outcome is QrFamilyOutcome.CommandApplied) {
                                unlocked = true
                            } else {
                                pinMsg = "Token rejected."
                            }
                        }
                    } else {
                        pinMsg = "Invalid Break-Glass code or OMNI1 token."
                    }
                }) { Text("Apply Emergency Unlock") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LockoutScreen(
    rules: List<LockRuleEntity>,
    usages: List<LockPoolUsageEntity>,
    activeSuspensions: List<LockSuspensionEntity>,
    activePipJournals: List<PipAppOpJournalEntity>,
    partnerModeEnabled: Boolean,
    drillModeEnabled: Boolean,
    onToggleDrillMode: (Boolean) -> Unit,
    onReleaseAllLocks: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        Text("Game Lockout & Focus", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Button(onClick = onReleaseAllLocks) { Text("Release All OmniMonitor Locks") }
    }
}
