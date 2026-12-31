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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.omniguard.app.GuardWidgetProvider
import com.omnimonitor.app.core.resilience.OemCompatibilityRegistry
import com.omnimonitor.app.core.qr.QrCodeCard
import com.omnimonitor.app.core.qr.QrScannerDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val READINESS_CHECKS = 5

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LockoutRoute(
    usageAccessGranted: Boolean,
    modifier: Modifier = Modifier,
    initialTabIndex: Int = 0,
    openUsage: Boolean = false,
    navigationRequest: Int = 0,
    onOpenDevices: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { AppDatabase.getInstance(context).lockDao() }

    val rules by dao.observeRules().collectAsState(initial = emptyList())
    val events by dao.observeLockEvents(30).collectAsState(initial = emptyList())
    val firewall by com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.state.collectAsState()
    val gamingDomainPackEnabled = firewall.gamingDomainPackEnabled
    val vpnDnsSinkholeActive = firewall.isActive
    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) {
            val vpnIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_START
            }
            androidx.core.content.ContextCompat.startForegroundService(context, vpnIntent)
        }
    }
    val liveBanner by GameLockoutCoordinator.liveBanner.collectAsState()
    val liveServiceRunning by GuardMonitorService.isRunning.collectAsState()

    // A second link to the same place counts too, so each one has its own number.
    var selectedTab by rememberSaveable(initialTabIndex, navigationRequest) { mutableIntStateOf(initialTabIndex) }
    var usageOpen by rememberSaveable(navigationRequest) { mutableStateOf(openUsage) }
    var usageToday by remember { mutableStateOf<UsageBreakdownReport?>(null) }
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
    var ruleUsage by remember { mutableStateOf<Map<String, RuleUsageSummary>>(emptyMap()) }
    var totpConfig by remember { mutableStateOf<TotpConfigEntity?>(null) }
    var openGap by remember { mutableStateOf(ProtectionHeartbeat.openGap(context)) }
    var healthStatus by remember { mutableStateOf<ProtectionHealthStatus?>(null) }
    var drillMode by remember { mutableStateOf(GameLockoutCoordinator.drillModeEnabled) }
    val gate = rememberOwnerGate(dao)
    val ownerSessionSeconds by rememberOwnerSessionSeconds()
    val ownerUnlocked = ownerSessionSeconds > 0L
    // Starts false so that secrets stay hidden until the credential check has finished.
    var noUnlockNeeded by remember { mutableStateOf(false) }
    val secretsVisible = ownerUnlocked || noUnlockNeeded
    val pendingTotpSecret by OwnerSetupSecrets.pendingTotpSecret.collectAsState()
    val recoveryCodesToSave by OwnerSetupSecrets.recoveryCodes.collectAsState()
    var totpConfirmInput by remember { mutableStateOf("") }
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
        OwnerSession.onPickerResult()
        if (uri != null && backupPassphrase.length >= 6) {
            scope.launch(Dispatchers.IO) {
                val res = runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("The chosen file cannot be written.")
                    out.use { GuardBackup.of(context).export(it, backupPassphrase.toCharArray()) }
                    val saved = context.contentResolver.openInputStream(uri) ?: error("The saved file cannot be read back.")
                    saved.use { GuardBackup.of(context).verify(it, backupPassphrase.toCharArray()) }
                    "Encrypted backup saved and checked."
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
        OwnerSession.onPickerResult()
        if (uri != null && backupPassphrase.length >= 6) {
            scope.launch(Dispatchers.IO) {
                val res = runCatching {
                    val input = context.contentResolver.openInputStream(uri) ?: error("The chosen file cannot be read.")
                    input.use { GuardBackup.restore(context, it, backupPassphrase.toCharArray()) }
                }
                withContext(Dispatchers.Main) {
                    res.onSuccess {
                        android.widget.Toast.makeText(
                            context,
                            if (it.authenticatorMustBeSetUpAgain) {
                                "Backup restored. Set up the authenticator again in Guard."
                            } else {
                                "Backup restored."
                            },
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        com.omnimonitor.app.core.resilience.ProcessRestarter.restart(context)
                    }.onFailure { statusMessage = "Nothing was restored: ${it.message}" }
                }
            }
        } else if (uri != null) {
            statusMessage = "Enter the backup passphrase (6+ chars) first."
        }
    }
    var showAdbSheet by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var autoSetChildAfterScan by remember { mutableStateOf(false) }
    var scannedChildRequest by remember { mutableStateOf<SignedChildRequest?>(null) }
    var access by remember(usageAccessGranted) { mutableStateOf(LiveAccess.read(context)) }
    val liveA11yEnabled = access.watcher
    val liveUsageGranted = access.usage
    val ignoringBatteryOpt = access.unrestrictedBattery
    val canDrawOverlays = access.overlay
    val isOwner = access.deviceOwner
    var attemptedA11yEnable by remember { mutableStateOf(false) }
    var showA11yPrePrompt by remember { mutableStateOf(false) }
    var useShuffledKeypad by remember { mutableStateOf(false) }
    var shuffledDigits by remember { mutableStateOf((0..9).shuffled()) }
    val isFocusFirstMode = remember {
        com.omnimonitor.app.core.datastore.DataPlanPreferences.getAppExperienceModeSync(context) ==
            com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST
    }
    var launchPromptEnabled by remember { mutableStateOf(GameLaunchPromptManager.isEnabled(context)) }
    var wrapUpEnabled by remember { mutableStateOf(DailyWrapUpNotifier.isEnabled(context)) }
    var parentModeOn by remember { mutableStateOf(ParentModeManager.isActive(context)) }
    var pausedToday by remember { mutableStateOf(false) }
    var allowedTodayMs by remember { mutableStateOf<Long?>(null) }
    var childSharesFingerprint by remember { mutableStateOf(ParentModeManager.isChildSharesFingerprint(context)) }
    var widgetFeedback by remember { mutableStateOf<String?>(null) }
    var showTechDiagnostics by remember { mutableStateOf(!isFocusFirstMode) }

    /** Some makers leave out a settings page. The main page always exists. */
    fun openSettings(intent: Intent) {
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            statusMessage = "This phone has no direct page for that. Search for it in Settings."
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access = LiveAccess.read(context)
        statusMessage = if (granted) "Notifications are on." else "Notifications stay off. You can allow them here at any time."
    }

    /** Android's own question when it can still be asked, otherwise the settings page. */
    fun allowNotifications() {
        val activity = context as? Activity
        if (NotificationAccess.canAsk(activity)) {
            NotificationAccess.markAsked(context)
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openSettings(NotificationAccess.settingsIntent(context))
        }
    }

    fun pinWidget() {
        widgetFeedback = if (GuardWidgetProvider.requestPin(context)) {
            "Confirm in the window of your home screen."
        } else {
            "This home screen does not let apps add widgets. Touch and hold an empty spot on it, choose Widgets, then OmniGuard."
        }
    }

    LaunchedEffect(secretsVisible) {
        if (!secretsVisible) {
            generatedCommandToken = null
            sharedPinInput = ""
        }
    }

    suspend fun refreshState() {
        val accessNow = LiveAccess.read(context)
        access = accessNow
        withContext(Dispatchers.IO) {
            val defaultRule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            discoveredGames = GameLockoutCoordinator.discoverInstalledGames(context, defaultRule.ruleId)
            activeSuspensions = dao.getActiveSuspensions()
            activePipJournals = dao.getActivePipJournals()
            totpConfig = dao.getTotpConfig()
            noUnlockNeeded = OwnerAuth.needsNoUnlock(context, dao)
            val nowUtc = TrustedTimeClock.now().trustedUtcMs
            usageToday = UsageSessionAggregator.today(dao, defaultRule, nowUtc)
            GrantsLedger.allowance(context, defaultRule, TrustedTimeClock.now(context = context).trustedUtcMs).let {
                allowedTodayMs = it.effectiveBudgetMs
                pausedToday = it.lockNow
            }
            parentModeOn = ParentModeManager.isActive(context)
            childSharesFingerprint = ParentModeManager.isChildSharesFingerprint(context)
            GuardWidgetProvider.requestUpdate(context)
            ruleUsage = dao.observeRules().first().associate { it.ruleId to FocusStreakTracker.load(dao, it, nowUtc) }
            val a11yExpected = ParentCommandEngine.hasLocalParentPin(context) || defaultRule.enabled || SelfProtection.isGuarding(context)
            healthStatus = ProtectionHealthMonitor.evaluate(
                context = context,
                usageAccessGranted = accessNow.usage,
                accessibilityWatcherEnabled = accessNow.watcher,
                accessibilityExpected = a11yExpected,
                heartbeatAgeMs = ProtectionHeartbeat.ageMs()
            )
        }
    }

    LaunchedEffect(Unit) { refreshState() }

    val partnerMode = totpConfig?.partnerMode == true
    val mainRule = rules.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }
    val mainUsage = ruleUsage[GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID]
    val usedMin = (mainUsage?.today?.usedMs ?: 0L) / 60_000L
    val budgetMin = (mainRule?.dailyBudgetMs ?: 0L) / 60_000L
    // With extra time and Holiday Grace, as the launch dialog and the widget count it.
    val todayMin = allowedTodayMs?.div(60_000L) ?: budgetMin
    val progress = if (todayMin > 0L) (usedMin.toFloat() / todayMin.toFloat()).coerceIn(0f, 1f) else 1f

    val secureScreen = partnerMode || generatedCommandToken != null || showQrScanner || ownerUnlocked ||
        pendingTotpSecret != null || recoveryCodesToSave.isNotEmpty()
    DisposableEffect(secureScreen) {
        val window = (context as? Activity)?.window
        if (secureScreen) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (secureScreen && !com.omnimonitor.app.core.security.AppLockGuard.flagSecureEnabled) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    // Call only from inside gate.require.
    suspend fun applyQuickPreset(minutes: Int, enable: Boolean) {
        withContext(Dispatchers.IO) {
            // Read the rule again: it may have changed while the PIN dialog was open.
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            dao.upsertRule(
                rule.copy(
                    dailyBudgetMs = minutes * 60_000L,
                    enabled = enable,
                    updatedAtUtc = System.currentTimeMillis()
                )
            )
        }
        if (enable) GameLockoutCoordinator.startEnforcementService(context)
        statusMessage = if (enable) "Active: ${minutes}m/day limit." else "Game guard paused."
        refreshState()
    }

    // Call only from inside gate.require. The daily limit stays as it is and is back after the daily reset.
    suspend fun setPausedToday(pause: Boolean) {
        withContext(Dispatchers.IO) {
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            if (!rule.enabled) dao.upsertRule(rule.copy(enabled = true, updatedAtUtc = System.currentTimeMillis()))
            if (pause) {
                GrantsLedger.lockNow(context, rule, 0, TrustedTimeClock.now(context = context).trustedUtcMs, "owner")
            } else {
                GrantsLedger.endLockNow(context, rule.ruleId)
            }
        }
        GameLockoutCoordinator.startEnforcementService(context)
        statusMessage = if (pause) "Games are paused for today. A pass or Parent Mode opens them earlier." else "Games follow the daily limit again."
        refreshState()
    }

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
    // Android sends no event when a permission changes. In split screen, or with a service that starts a moment after
    // the return from Settings, this screen does not resume again either.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                kotlinx.coroutines.delay(LiveAccess.RECHECK_MS)
                if (LiveAccess.read(context) != access) refreshState()
            }
        }
    }
    val effectiveRole = if (isOwner && !sharedOnly) DeviceRole.CHILD_MANAGED else deviceRole
    val isChildLocked = ChildModePolicy.isChildRestricted(effectiveRole, isOwner)

    OwnerGateDialog(gate)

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
                        QrPairingAndCommandHandler.handleScannedPayload(
                            context, dao, raw, nowUtc,
                            ownerAuthorized = OwnerAuth.isAuthorized(context, dao)
                        )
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

    if (usageOpen) {
        UsageTimeScreen(onBack = { usageOpen = false }, modifier = modifier)
        return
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
                DeviceRole.CHILD_MANAGED -> "Personal space • Protected by Focus Guard"
                DeviceRole.ADULT_PARENT -> "Family plan • Paired phone"
                DeviceRole.STANDALONE -> "Simple daily game limits, scheduled focus blocks & second-device lock."
            }
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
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

        if (!noUnlockNeeded) {
            item {
                GroupedSection {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (ownerUnlocked) {
                                "Owner unlocked • Locks in ${ownerSessionSeconds / 60}m ${ownerSessionSeconds % 60}s or when you leave"
                            } else {
                                "Changes need your PIN or code"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        if (ownerUnlocked) {
                            OutlinedButton(onClick = {
                                OwnerSession.clear()
                                statusMessage = "Locked now."
                            }) { Text("Lock Now") }
                        } else {
                            Button(onClick = { gate.require("Unlock owner controls") {} }) { Text("Unlock") }
                        }
                    }
                }
            }
        }

        if (recoveryCodesToSave.isNotEmpty()) {
            item {
                GroupedSection(title = "Save your recovery codes") {
                    if (secretsVisible) {
                        Text(
                            "Each code unlocks once if you lose your PIN or authenticator. They are shown only now.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(recoveryCodesToSave.joinToString("\n"), fontFamily = FontFamily.Monospace)
                        Button(onClick = { OwnerSetupSecrets.markRecoveryCodesSaved() }) { Text("I Saved Them") }
                    } else {
                        Text("New recovery codes are waiting.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { gate.require("Show new recovery codes") {} }) { Text("Show") }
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
                        } else if (UrlBarGamingWatcher.isServiceEnabled(context)) {
                            "Browser/App Watcher is switched on, but this phone stopped it. In Accessibility settings, turn it off and on again."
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

        openGap?.let { gap ->
            item {
                GroupedSection(title = "OmniGuard was not running") {
                    val maker = remember { OemCompatibilityRegistry.evaluate() }
                    Text(gap.describe() + ".", style = MaterialTheme.typography.bodyMedium)
                    Text(maker.recommendedAction, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Then restart the phone. If it stops again, this message comes back.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { OemCompatibilityRegistry.openOemAutostartOrBatterySettings(context) }) { Text("Open settings") }
                        TextButton(onClick = {
                            gate.require("Clear this warning") {
                                ProtectionHeartbeat.dismissGap(context)
                                openGap = null
                            }
                        }) { Text("Done") }
                    }
                }
            }
        }

        val pendingChecks = listOf(
            !liveUsageGranted, !liveServiceRunning, !ignoringBatteryOpt, !canDrawOverlays, !access.notifications
        ).count { it }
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
                            Text("Guard Readiness (${READINESS_CHECKS - pendingChecks}/$READINESS_CHECKS)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (readinessExpanded) "Tap to collapse setup checks" else "1-tap Fix Next, or tap to review all checks",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = {
                                when {
                                    !liveUsageGranted -> openSettings(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    !canDrawOverlays -> openSettings(
                                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                    !ignoringBatteryOpt -> openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    !liveServiceRunning -> {
                                        GameLockoutCoordinator.startEnforcementService(context)
                                        statusMessage = "Live guard started."
                                    }
                                    else -> allowNotifications()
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
                            WebGameBlocking.inAppPagesNote(firewall)?.let { note ->
                                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!liveUsageGranted) {
                                    OutlinedButton(onClick = {
                                        openSettings(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }) { Text("Usage Access") }
                                }
                                if (!canDrawOverlays) {
                                    Button(onClick = {
                                        openSettings(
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
                            if (!access.notifications) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Notifications are off, so time warnings, the live timer and the daily wrap-up stay hidden.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(onClick = { allowNotifications() }) { Text("Allow Notifications") }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    openSettings(appInfo)
                                }) { Text("App Info") }
                                if (!ignoringBatteryOpt) {
                                    OutlinedButton(onClick = {
                                        openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
                if (parentModeOn) {
                    item {
                        GroupedSection(title = "Parent Mode Is On") {
                            Text("Limits are paused. ${ParentModeManager.HOW_IT_ENDS}", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { ParentModeManager.endNow(context) }
                                        refreshState()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("End Now") }
                        }
                    }
                }
                item {
                    val sem = LocalOmniSemanticColors.current
                    val left = (todayMin - usedMin).coerceAtLeast(0L)
                    val ringColor = when {
                        progress >= 0.95f -> sem.critical
                        progress >= 0.75f -> sem.warning
                        else -> sem.good
                    }
                    val trackColor = MaterialTheme.colorScheme.surfaceVariant
                    GroupedSection {
                        SwitchRow(
                            checked = mainRule?.enabled == true,
                            onCheckedChange = { on ->
                                gate.require(if (on) "Turn on the game limit" else "Pause the game limit") {
                                    scope.launch { applyQuickPreset(budgetMin.toInt(), on) }
                                }
                            }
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
                                    text = if (parentModeOn) "Limits Paused by Parent Mode" else if (mainRule?.enabled == true) "Focus Guard Active" else "Focus Guard Paused",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "${usedMin}m used • ${left}m left of ${todayMin}m",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        val streak = mainUsage?.streak
                        if (streak != null && streak.streakDays > 0) {
                            StatusPill(
                                text = "Focus Streak: ${streak.streakDays}d under budget (${streak.totalMinutesSaved}m saved)",
                                tone = StatusTone.GOOD
                            )
                        }

                            Text("1-Tap Focus Presets", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    gate.require(if (pausedToday) "Resume games for today" else "Pause games for today") {
                                        scope.launch { setPausedToday(!pausedToday) }
                                    }
                                }) { Text(if (pausedToday) "Resume Today" else "Pause for Today", maxLines = 1) }
                                OutlinedButton(onClick = {
                                    gate.require("Set the daily limit to 30 minutes") {
                                        scope.launch { applyQuickPreset(30, true) }
                                    }
                                }) { Text("30m", maxLines = 1) }
                                OutlinedButton(onClick = {
                                    gate.require("Set the daily limit to 60 minutes") {
                                        scope.launch { applyQuickPreset(60, true) }
                                    }
                                }) { Text("60m", maxLines = 1) }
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
                                Text(liveStatusText(liveBanner!!.action), fontWeight = FontWeight.Bold)
                                Text("${GameLockoutCoordinator.getHumanAppLabel(context, liveBanner!!.packageName)} • ${liveBanner!!.remainingBudgetMs / 60_000L}m left today")
                            }
                        }
                    }
                }

                item {
                    UsageTimeCard(usageToday) {
                        OutlinedButton(onClick = { usageOpen = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("See When & Where")
                        }
                    }
                }

                item {
                    GroupedSection(title = "Time Reminders") {
                        SwitchRow(
                            checked = launchPromptEnabled,
                            onCheckedChange = { on ->
                                gate.require("Change the dialog on game launch") {
                                    launchPromptEnabled = on
                                    GameLaunchPromptManager.setEnabled(context, on)
                                }
                            }
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Show remaining time dialog on game launch")
                                if (!canDrawOverlays && !liveA11yEnabled) {
                                    Text(
                                        "Needs the overlay permission or the Browser/App Watcher.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        if (deviceRole != DeviceRole.CHILD_MANAGED) {
                            SwitchRow(
                                checked = childSharesFingerprint,
                                onCheckedChange = { on ->
                                    gate.require("Change fingerprint unlock") {
                                        childSharesFingerprint = on
                                        ParentModeManager.setChildSharesFingerprint(context, on)
                                    }
                                }
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("A child's finger is saved on this phone")
                                    Text(
                                        "Then a fingerprint does not open limits, only the PIN or a code.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        SwitchRow(
                            checked = wrapUpEnabled,
                            onCheckedChange = { on ->
                                gate.require("Change the daily wrap-up") {
                                    wrapUpEnabled = on
                                    DailyWrapUpNotifier.setEnabled(context, on)
                                    if (on && !access.notifications) allowNotifications()
                                }
                            }
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Daily wrap-up notification")
                                Text(
                                    if (access.notifications) "A quiet summary after ${DailyWrapUpNotifier.FIRST_HOUR}:00."
                                    else "Notifications are off, so it cannot appear.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        OutlinedButton(onClick = { pinWidget() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Add Home Screen Widget")
                        }
                        widgetFeedback?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                item { LockSelfTestCard() }

                item {
                    GroupedSection(title = "Quick Toggles") {
                            SwitchRow(checked = sleepEnabled, onCheckedChange = { on ->
                                gate.require(if (on) "Turn on Night Quiet" else "Turn off Night Quiet") {
                                    sleepEnabled = on
                                    GameLockoutCoordinator.setScheduleEnabled(context, "sleep", on)
                                }
                            }) {
                                Text(GameLockoutCoordinator.sleepSchedule.name)
                            }
                            var holidayGraceOn by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) {
                                holidayGraceOn = withContext(Dispatchers.IO) {
                                    val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
                                    GrantsLedger.allowance(context, rule, TrustedTimeClock.now(context = context).trustedUtcMs)
                                        .holidayGraceMinutes > 0
                                }
                            }
                            SwitchRow(
                                checked = holidayGraceOn,
                                onCheckedChange = { enabled ->
                                    gate.require("Change Holiday Grace") {
                                        val mins = if (enabled) 30 else 0
                                        scope.launch(Dispatchers.IO) {
                                            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
                                            GrantsLedger.setHolidayGrace(
                                                context, rule, mins, TrustedTimeClock.now(context = context).trustedUtcMs, "owner"
                                            )
                                        }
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
                                                FamilyOutbox.send(context, tok)
                                            }
                                        }
                                        statusMessage = if (enabled) "Holiday Grace (+30m a day) enabled for ${GrantsLedger.HOLIDAY_GRACE_DAYS} days." else "Holiday Grace turned off."
                                    }
                                }
                            ) {
                                Text("Holiday Grace (+30m extra)")
                            }
                            SwitchRow(
                                checked = mindfulPauseEnabled,
                                onCheckedChange = { on ->
                                    gate.require("Change the mindful pause") {
                                        mindfulPauseEnabled = on
                                        GameLockoutCoordinator.setMindfulPauseEnabled(context, on)
                                    }
                                }
                            ) {
                                Text("10s Mindful Pause Before Games")
                            }
                            SwitchRow(
                                checked = gamingDomainPackEnabled,
                                onCheckedChange = { on ->
                                    gate.require("Change web game blocking") {
                                        WebGameBlocking.setEnabled(context, on)
                                    }
                                }
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Block Web Games in Browsers")
                                    WebGameBlocking.inAppPagesNote(firewall)?.let { note ->
                                        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            SwitchRow(
                                checked = vpnDnsSinkholeActive,
                                onCheckedChange = { enable ->
                                    gate.require(if (enable) "Turn on the DNS sinkhole" else "Turn off the DNS sinkhole") {
                                        if (enable) {
                                            WebGameBlocking.setSinkholeEnabled(context, true)
                                            val prep = android.net.VpnService.prepare(context)
                                            if (prep != null) {
                                                vpnPrepareLauncher.launch(prep)
                                            } else {
                                                val vpnIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                                                    action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_START
                                                }
                                                androidx.core.content.ContextCompat.startForegroundService(context, vpnIntent)
                                            }
                                        } else {
                                            val stopIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                                                action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_STOP
                                            }
                                            WebGameBlocking.setSinkholeEnabled(context, false)
                                            context.startService(stopIntent)
                                        }
                                    }
                                }
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Local DNS Sinkhole (In-App WebViews)")
                                    Text(
                                        if (firewall.isActive && firewall.bypassedByPrivateDns) {
                                            "Private DNS is set to a provider in Android's network settings, so it goes around " +
                                                "this filter. Set it to Automatic."
                                        } else if (firewall.dnsSinkholePaused) {
                                            "Paused while apps are blocked from the internet."
                                        } else {
                                            "Needed for pages that open inside apps such as Telegram or Discord. Blocks web games and YouTube there."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            if (!isChildLocked) {
                                OutlinedButton(onClick = {
                                    gate.require("Unlock all apps") {
                                        scope.launch {
                                            val count = withContext(Dispatchers.IO) {
                                                GrantsLedger.endLockNow(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
                                                GameLockoutCoordinator.releaseAllLocks(context)
                                            }
                                            statusMessage = "Unlocked all ($count entries restored)."
                                            refreshState()
                                        }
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
                            SwitchRow(checked = includeYoutube, onCheckedChange = { includeYoutube = it }) {
                                Text("Include YouTube in Shared Lock", style = MaterialTheme.typography.bodyMedium)
                            }
                            SwitchRow(checked = includeSpotify, onCheckedChange = { includeSpotify = it }) {
                                Text("Include Spotify in Shared Lock", style = MaterialTheme.typography.bodyMedium)
                            }
                            var countOnlyYoutube by remember {
                                mutableStateOf(GameLockoutCoordinator.isCountOnlyYoutubeEnabled(context))
                            }
                            SwitchRow(
                                checked = countOnlyYoutube,
                                onCheckedChange = { on ->
                                    gate.require("Change how YouTube is counted") {
                                        countOnlyYoutube = on
                                        GameLockoutCoordinator.setCountOnlyYoutubeEnabled(context, on)
                                        statusMessage = if (on) {
                                            "YouTube set to Count-Only on this device (never closed/locked)."
                                        } else {
                                            "YouTube set to normal quota enforcement."
                                        }
                                    }
                                }
                            ) {
                                Text(
                                    "Count YouTube in session time, but never close/lock it",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            var blockShorts by remember {
                                mutableStateOf(UrlBarGamingWatcher.loadShortsBlockingPref(context))
                            }
                            SwitchRow(
                                checked = blockShorts,
                                onCheckedChange = { on ->
                                    gate.require("Change Shorts blocking") {
                                        blockShorts = on
                                        UrlBarGamingWatcher.setShortsBlockingEnabled(context, on)
                                        statusMessage = if (on) {
                                            "YouTube Shorts guard enabled (App + Browser /shorts/)."
                                        } else {
                                            "YouTube Shorts guard disabled."
                                        }
                                    }
                                }
                            ) {
                                Text(
                                    "Block YouTube Shorts (App + Browser)",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            OutlinedTextField(
                                value = sharedPinInput,
                                onValueChange = { sharedPinInput = it.filter { c -> c.isDigit() }.take(8) },
                                label = { Text(if (pinConfigured) "New Quick PIN (4–8 digits, optional)" else "Set 4–8 Digit Quick PIN") },
                                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            SwitchRow(
                                checked = useShuffledKeypad,
                                onCheckedChange = {
                                    useShuffledKeypad = it
                                    if (it) shuffledDigits = (0..9).shuffled()
                                }
                            ) {
                                Text("Shuffled keypad (anti-shoulder-surfing)", style = MaterialTheme.typography.bodySmall)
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
                                    gate.require("Change Shared Phone Mode and its PIN") {
                                        scope.launch {
                                            if (sharedPinInput.length >= 4) {
                                                ParentCommandEngine.setLocalParentPin(context, sharedPinInput)
                                                pinConfigured = true
                                                // Whoever set the PIN is the owner, so show them the codes without asking again.
                                                OwnerSession.open()
                                                withContext(Dispatchers.IO) { OwnerSetupSecrets.ensureRecoveryCodes(dao) }
                                            } else if (!pinConfigured) {
                                                statusMessage = "Enter at least 4 digits for the Quick PIN."
                                                return@launch
                                            }
                                            withContext(Dispatchers.IO) {
                                                GameLockoutCoordinator.activateSharedDeviceDefaults(context, includeSpotify, includeYoutube)
                                            }
                                            sharedPinInput = ""
                                            statusMessage = "Shared Phone Mode active (Games${if (includeYoutube) " + YouTube" else ""}${if (includeSpotify) " + Spotify" else ""} & Night Quiet locked)."
                                            refreshState()
                                        }
                                    }
                                }) {
                                    Text(if (pinConfigured) "Activate Shared Mode" else "Set PIN & Activate")
                                }
                                if (pinConfigured) {
                                    OutlinedButton(onClick = {
                                        gate.require("Remove the Quick PIN") {
                                            ParentCommandEngine.clearLocalParentPin(context)
                                            pinConfigured = false
                                            sharedPinInput = ""
                                            statusMessage = "Quick PIN cleared."
                                            scope.launch {
                                                // Without any code left, nobody could get past the protection.
                                                withContext(Dispatchers.IO) { SelfProtection.reconcile(context, dao) }
                                                refreshState()
                                            }
                                        }
                                    }) { Text("Clear PIN") }
                                }
                            }
                            if (pinConfigured) {
                                OutlinedButton(
                                    onClick = {
                                        gate.require("Create new recovery codes") {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { OwnerSetupSecrets.createRecoveryCodes(dao) }
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Generate 1-Tap Emergency Recovery Codes") }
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
                            gate.require("Add an app to the limit") {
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
                            gate.require("Add all listed apps to the limit") {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        filteredGames.forEach { g ->
                                            GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, g.packageName, true)
                                        }
                                    }
                                    statusMessage = "Included ${filteredGames.size} games."
                                    refreshState()
                                }
                            }
                        }) { Text("Select All (${filteredGames.size})") }
                        OutlinedButton(onClick = {
                            gate.require("Remove all listed apps from the limit") {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        filteredGames.forEach { g ->
                                            GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, g.packageName, false)
                                        }
                                    }
                                    statusMessage = "Excluded ${filteredGames.size} games."
                                    refreshState()
                                }
                            }
                        }) { Text("Clear All") }
                    }
                }
                items(filteredGames, key = { it.packageName }) { game ->
                    GroupedSection {
                        SwitchRow(
                            checked = game.includedInPool,
                            onCheckedChange = { include ->
                                gate.require("Change which apps are limited") {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, game.packageName, include)
                                        }
                                        refreshState()
                                    }
                                }
                            }
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(game.label, fontWeight = FontWeight.Medium)
                                val sub = if (game.classification == GameClassification.PWA_HEURISTIC_CANDIDATE) {
                                    "${game.packageName} • WebAPK/Instant Game (tap to confirm)"
                                } else game.packageName
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            // TAB 2: SCHEDULES & RULES
            2 -> {
                item {
                    GroupedSection(title = "Focus Schedules") {
                            var sleepLabel by remember { mutableStateOf(GameLockoutCoordinator.sleepSchedule.name) }
                            SwitchRow(checked = sleepEnabled, onCheckedChange = { on ->
                                gate.require(if (on) "Turn on Night Quiet" else "Turn off Night Quiet") {
                                    sleepEnabled = on
                                    GameLockoutCoordinator.setScheduleEnabled(context, "sleep", on)
                                }
                            }) {
                                Text(sleepLabel)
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
                                            gate.require("Change the Night Quiet hours") {
                                                GameLockoutCoordinator.setSleepWindow(context, startMin, endMin)
                                                sleepLabel = GameLockoutCoordinator.sleepSchedule.name
                                            }
                                        },
                                        label = { Text(lbl, maxLines = 1) }
                                    )
                                }
                            }
                            SwitchRow(checked = studyEnabled, onCheckedChange = { on ->
                                gate.require(if (on) "Turn on Study Lockout" else "Turn off Study Lockout") {
                                    studyEnabled = on
                                    GameLockoutCoordinator.setScheduleEnabled(context, "study", on)
                                }
                            }) {
                                Text("Study Lockout (09:00–12:00)")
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
                                    gate.require("Create a rule") {
                                        val mins = customRuleMins.toIntOrNull() ?: 30
                                        scope.launch {
                                            withContext(Dispatchers.IO) { GameLockoutCoordinator.createCustomRule(context, customRuleName, mins) }
                                            customRuleName = ""
                                            statusMessage = "Created rule ($mins m/day)."
                                            refreshState()
                                        }
                                    }
                                }) { Text("Create") }
                            }
                        }
                    }
                }
                items(rules, key = { it.ruleId }) { rule ->
                    val usage = ruleUsage[rule.ruleId]?.today
                    var expandedRuleApps by remember(rule.ruleId) { mutableStateOf(false) }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SwitchRow(
                                checked = rule.enabled,
                                onCheckedChange = { on ->
                                    gate.require(if (on) "Turn on ${rule.name}" else "Turn off ${rule.name}") {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                dao.upsertRule(rule.copy(enabled = on, updatedAtUtc = System.currentTimeMillis()))
                                            }
                                            refreshState()
                                        }
                                    }
                                }
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(rule.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "Used: ${(usage?.usedMs ?: 0L) / 60_000L} / ${rule.dailyBudgetMs / 60_000L} min • Reset ${rule.resetHour}:00",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            if (rule.ruleId != GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { expandedRuleApps = !expandedRuleApps }) {
                                        Text(if (expandedRuleApps) "Hide Apps" else "Pick Apps")
                                    }
                                    OutlinedButton(onClick = {
                                        gate.require("Delete ${rule.name}") {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { dao.deleteCustomRuleWithMembers(rule.ruleId) }
                                                statusMessage = "Deleted rule ${rule.name}."
                                                refreshState()
                                            }
                                        }
                                    }) { Text("Delete") }
                                }
                                if (expandedRuleApps && discoveredGames.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        discoveredGames.take(8).forEach { app ->
                                            FilterChip(
                                                selected = false,
                                                onClick = {
                                                    gate.require("Add an app to ${rule.name}") {
                                                        scope.launch {
                                                            withContext(Dispatchers.IO) {
                                                                GameLockoutCoordinator.setAppPoolMembership(context, rule.ruleId, app.packageName, included = true)
                                                            }
                                                            statusMessage = "Added ${app.label} to ${rule.name}."
                                                            refreshState()
                                                        }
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
                    val canUseShell by produceState(false) {
                        value = withContext(Dispatchers.IO) { PrivilegedShellExecutor.isAvailable() }
                    }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Focus Sprints, Wind-Down & Earn Time", fontWeight = FontWeight.SemiBold)
                            if (canUseShell) {
                                SwitchRow(
                                    checked = grayscaleWindDown,
                                    onCheckedChange = { on ->
                                        gate.require("Change grayscale") {
                                            scope.launch(Dispatchers.IO) {
                                                val ok = DeviceOwnerEnforcer.setGrayscaleWindDown(on)
                                                withContext(Dispatchers.Main) {
                                                    grayscaleWindDown = if (ok) on else grayscaleWindDown
                                                    statusMessage = if (ok) "Grayscale Wind-Down ${if (on) "ON" else "OFF"}." else "Requires root or Shizuku."
                                                }
                                            }
                                        }
                                    }
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Grayscale Wind-Down")
                                        Text(
                                            "Turns the display grey. Needs root or Shizuku.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            Text("Study Sprint Allowlist (pauses distracting apps):", style = MaterialTheme.typography.bodySmall)
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(25, 45, 60).forEach { sprintMin ->
                                    OutlinedButton(
                                        onClick = {
                                            gate.require("Start a study sprint") {
                                                scope.launch {
                                                    val applied = withContext(Dispatchers.IO) {
                                                        GameLockoutCoordinator.startStudySprint(context, sprintMin)
                                                    }
                                                    statusMessage = "Study Sprint active for ${applied}m."
                                                    refreshState()
                                                }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("${sprintMin}m", maxLines = 1) }
                                }
                                OutlinedButton(
                                    onClick = {
                                        gate.require("Stop the study sprint") {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { GameLockoutCoordinator.stopStudySprint(context) }
                                                statusMessage = "Study Sprint stopped."
                                                refreshState()
                                            }
                                        }
                                    }
                                ) { Text("Stop") }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        gate.require("Award 15 minutes") {
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    GameLockoutCoordinator.grantEarnedTimeMinutes(context, 15, "chore_or_study")
                                                }
                                                statusMessage = "Awarded +15m Earn Time credit."
                                                refreshState()
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Earn Time +15m") }
                                // It is signed for a second phone, which the shared flavor does not have.
                                if (!sharedOnly) OutlinedButton(
                                    onClick = {
                                        gate.require("Create a TapBlok QR") {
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
                    SelfProtectionCard(
                        gate = gate,
                        dao = dao,
                        refreshKey = listOf(resumeTick, access, totpConfig, noUnlockNeeded),
                        onMessage = { statusMessage = it },
                        onChanged = {
                            deviceRole = ParentCommandEngine.getRole(context)
                            scope.launch { refreshState() }
                        }
                    )
                }
                item {
                    AppUpdateCard(gate = gate, refreshKey = listOf(resumeTick, access), onMessage = { statusMessage = it })
                }
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Second-Device Lock (TOTP)", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    gate.require("Set up the authenticator lock") {
                                        scope.launch {
                                            OwnerSetupSecrets.beginTotpSetup()
                                            totpConfirmInput = ""
                                            statusMessage = "Add the secret to your authenticator, then enter its code to turn the lock on."
                                        }
                                    }
                                }) { Text(if (totpConfig?.enabled == true) "Rotate Lock" else "Enable Lock") }

                                if (totpConfig?.enabled == true) {
                                    OutlinedButton(onClick = {
                                        gate.require("Change partner mode") {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { totpConfig?.let { dao.upsertTotpConfig(it.copy(partnerMode = !it.partnerMode)) } }
                                                refreshState()
                                            }
                                        }
                                    }) { Text(if (partnerMode) "Partner: ON" else "Partner: OFF") }
                                }
                            }

                            val pendingSecret = pendingTotpSecret
                            if (pendingSecret != null && !secretsVisible) {
                                OutlinedButton(onClick = { gate.require("Continue authenticator setup") {} }) {
                                    Text("Continue Setup")
                                }
                            }
                            if (pendingSecret != null && secretsVisible) {
                                val otpUri = TotpEngine.buildOtpAuthUri("User", "OmniMonitor", pendingSecret)
                                Text("Secret: $pendingSecret", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                OutlinedTextField(
                                    value = totpConfirmInput,
                                    onValueChange = { totpConfirmInput = it.filter(Char::isDigit).take(6) },
                                    label = { Text("6-digit code from the authenticator") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled = totpConfirmInput.length == 6,
                                        onClick = {
                                            val code = totpConfirmInput
                                            scope.launch {
                                                val ok = withContext(Dispatchers.IO) {
                                                    OwnerAuth.isAuthorized(context, dao) &&
                                                        OwnerSetupSecrets.confirmTotpSetup(
                                                            dao, code, TrustedTimeClock.now().trustedUtcMs
                                                        )
                                                }
                                                totpConfirmInput = ""
                                                if (ok) OwnerSession.open()
                                                statusMessage = if (ok) {
                                                    "Second-device lock is on. Save your recovery codes."
                                                } else {
                                                    "That code does not match. Check the authenticator and try again."
                                                }
                                                refreshState()
                                            }
                                        }
                                    ) { Text("Confirm") }
                                    OutlinedButton(onClick = { OwnerSetupSecrets.cancelTotpSetup() }) { Text("Cancel") }
                                }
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
                                        gate.require("Start a 15-minute pass") {
                                            scope.launch {
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                withContext(Dispatchers.IO) {
                                                    GrantsLedger.startPass(context, TimedPassAndFriction.createTimedPass(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, 15, nowUtc, "runtime"))
                                                    GameLockoutCoordinator.releaseAllLocks(context)
                                                }
                                                statusMessage = "15-min pass active."
                                            }
                                        }
                                    }) { Text("15m Pass") }
                                    OutlinedButton(onClick = {
                                        gate.require("Start a 24-hour break-glass") {
                                            scope.launch {
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                withContext(Dispatchers.IO) {
                                                    GrantsLedger.startPass(context, TimedPassAndFriction.createBreakGlassTimer(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, nowUtc, "runtime"))
                                                    GameLockoutCoordinator.releaseAllLocks(context)
                                                }
                                                statusMessage = "24h Break-Glass started."
                                            }
                                        }
                                    }) { Text("24h Break-Glass") }
                                    OutlinedButton(onClick = {
                                        gate.require("Export the digest") {
                                            scope.launch {
                                                val csv = PartnerDigestExporter.exportPrivacyMinimalCsv(rules, ruleUsage.values.mapNotNull { it.today }, events)
                                                val outFile = withContext(Dispatchers.IO) {
                                                    ShareLinkUtils.shareCsv(
                                                        context, "OmniMonitor Digest", "omnimonitor_digest_${System.currentTimeMillis()}.csv", csv
                                                    )
                                                }
                                                statusMessage = "Saved Digest CSV (${csv.lines().size - 1} rows) to ${outFile.name}."
                                            }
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
                                SwitchRow(checked = drillMode, onCheckedChange = { on ->
                                    gate.require(if (on) "Turn on Practice Mode" else "Turn off Practice Mode") {
                                        drillMode = on
                                        GameLockoutCoordinator.drillModeEnabled = on
                                    }
                                }) {
                                    Text("Practice Mode (No Real Lock)")
                                }
                            }
                            if (healthStatus != null && healthStatus!!.protectionDegraded) {
                                Text("Protection is not complete. Guard Readiness shows what is missing.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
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
                                    Text("Lock method: ${PrivilegedShellExecutor.modeLabel()}", style = MaterialTheme.typography.bodySmall)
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
                                    gate.require("Switch to Personal mode") {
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
                                                gate.require("Change the phone mode") {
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
                                                        if (ChildModePolicy.canSwitchRole(deviceRole, role, isOwner, true)) {
                                                            deviceRole = role
                                                            ParentCommandEngine.setRole(context, role)
                                                            statusMessage = "Device role set to ${role.name}."
                                                        } else {
                                                            statusMessage = "This phone is managed, so its mode cannot be changed here."
                                                        }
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
                                value = when {
                                    secretsVisible || pairedSecretInput.isBlank() -> pairedSecretInput
                                    else -> "Hidden until you unlock"
                                },
                                onValueChange = { pairedSecretInput = it },
                                label = { Text("Shared Pairing Secret (Base32)") },
                                readOnly = true,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    gate.require("Scan a pairing or command QR") {
                                        autoSetChildAfterScan = false
                                        showQrScanner = true
                                    }
                                }) { Text("Scan QR") }
                                OutlinedButton(onClick = {
                                    gate.require("Scan and join a family") {
                                        autoSetChildAfterScan = true
                                        showQrScanner = true
                                    }
                                }) { Text("Scan & Join") }
                                OutlinedButton(onClick = {
                                    gate.require("Create a new pairing secret") {
                                        val generated = TotpEngine.encodeBase32(TotpEngine.generateSecretBytes(20))
                                        pairedSecretInput = generated
                                        ParentCommandEngine.setPairedSecretBase32(context, generated)
                                        statusMessage = "Generated shared pairing secret. Tap '2-Min Pair Code' below to show QR."
                                    }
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
                                            gate.require("Approve the time request") {
                                                val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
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
                                                FamilyOutbox.send(context, tok)
                                                ParentCommandEngine.clearPendingChildRequest(context)
                                                scannedChildRequest = null
                                                statusMessage = "Approved +${mins}m (queued for sync, QR ready)."
                                            }
                                        }) { Text("Approve +${scannedChildRequest!!.requestedMinutes}m") }
                                        OutlinedButton(onClick = {
                                            gate.require("Offer 5 minutes") {
                                                val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
                                                val tok = ParentCommandEngine.signCommand(
                                                    TotpEngine.decodeBase32(b),
                                                    ParentCommandType.GRANT_PASS,
                                                    GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                    5,
                                                    ParentCommandEngine.nextParentSequence(context),
                                                    TrustedTimeClock.now().trustedUtcMs
                                                ).toTokenString()
                                                generatedCommandToken = tok
                                                FamilyOutbox.send(context, tok)
                                                ParentCommandEngine.clearPendingChildRequest(context)
                                                scannedChildRequest = null
                                                statusMessage = "Counter-offered +5m wrap-up pass (queued for sync, QR ready)."
                                            }
                                        }) { Text("Counter +5m") }
                                        OutlinedButton(onClick = {
                                            gate.require("Answer the time request later") {
                                                ParentCommandEngine.clearPendingChildRequest(context)
                                                scannedChildRequest = null
                                                statusMessage = "Deferred request — talk later."
                                            }
                                        }) { Text("Later") }
                                    }
                                }
                                val b32 = ParentCommandEngine.getPairedSecretBase32(context)
                                if (!b32.isNullOrBlank() && !secretsVisible) {
                                    OutlinedButton(onClick = { gate.require("Show the pass code") {} }) { Text("Show Pass Code") }
                                } else if (!b32.isNullOrBlank()) {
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
                                Text("Grant Extra Time (1 tap, sync + QR):", fontWeight = FontWeight.Medium)
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf(5, 15, 30, 60).forEach { mins ->
                                        OutlinedButton(
                                            onClick = {
                                                gate.require("Grant extra time") {
                                                    val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
                                                    val tok = ParentCommandEngine.signCommand(
                                                        TotpEngine.decodeBase32(b),
                                                        ParentCommandType.GRANT_PASS,
                                                        GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                        mins,
                                                        ParentCommandEngine.nextParentSequence(context),
                                                        TrustedTimeClock.now().trustedUtcMs
                                                    ).toTokenString()
                                                    generatedCommandToken = tok
                                                    FamilyOutbox.send(context, tok)
                                                    statusMessage = "+${mins}m pass queued. Delivery status is shown below."
                                                }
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
                                                    gate.require("Set the paired phone's daily limit") {
                                                        val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
                                                        val tok = ParentCommandEngine.signCommand(
                                                            TotpEngine.decodeBase32(b),
                                                            ParentCommandType.SET_BUDGET,
                                                            GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                            capMins,
                                                            ParentCommandEngine.nextParentSequence(context),
                                                            TrustedTimeClock.now().trustedUtcMs
                                                        ).toTokenString()
                                                        generatedCommandToken = tok
                                                        FamilyOutbox.send(context, tok)
                                                        statusMessage = "Set ${capMins}m/day cap (queued, QR below)."
                                                    }
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("${capMins}m", maxLines = 1) }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            gate.require("Lock the paired phone") {
                                                val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
                                                val tok = ParentCommandEngine.signCommand(
                                                    TotpEngine.decodeBase32(b),
                                                    ParentCommandType.LOCK_NOW,
                                                    GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                    0,
                                                    ParentCommandEngine.nextParentSequence(context),
                                                    TrustedTimeClock.now().trustedUtcMs
                                                ).toTokenString()
                                                generatedCommandToken = tok
                                                FamilyOutbox.send(context, tok)
                                            }
                                        }) { Text("Lock Now") }
                                        OutlinedButton(onClick = {
                                            gate.require("Unlock the paired phone") {
                                                val b = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
                                                val tok = ParentCommandEngine.signCommand(
                                                    TotpEngine.decodeBase32(b),
                                                    ParentCommandType.UNLOCK_ALL,
                                                    GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                    0,
                                                    ParentCommandEngine.nextParentSequence(context),
                                                    TrustedTimeClock.now().trustedUtcMs
                                                ).toTokenString()
                                                generatedCommandToken = tok
                                                FamilyOutbox.send(context, tok)
                                            }
                                        }) { Text("Unlock All") }
                                    }
                                }
                                CommandDeliveryList()
                                if (generatedCommandToken != null && secretsVisible) {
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
                        val reports = ChildReports.all(context)
                        val otherApps = ChildReports.appsWithoutStatus(context)
                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                        GroupedSection(title = "Paired Phone • Restricted Apps & Usage") {
                            reports.forEach { report ->
                                if (reports.size > 1) Text(report.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                val age = report.ageMinutes(nowUtc)
                                StatusPill(
                                    text = if (age >= 30L) {
                                        "Sync paused (${age}m ago) — battery saver, offline, or guard stopped"
                                    } else {
                                        "Guard active (${age}m ago)"
                                    },
                                    tone = if (age >= 30L) StatusTone.WARNING else StatusTone.GOOD
                                )
                                Text(report.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                RestrictedAppsLine(report.restrictedApps)
                            }
                            if (otherApps.isNotEmpty() || reports.isEmpty()) RestrictedAppsLine(otherApps)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (reports.isEmpty()) "Sync over Wi-Fi or scan Status QR from paired phone" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(onClick = {
                                    gate.require("Scan the paired phone's status") {
                                        showQrScanner = true
                                    }
                                }) { Text("Scan Status") }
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
                                        gate.require("Change the trust level") {
                                            val updated = agreement.copy(trustTier = tier, lastReviewedUtc = nowUtc)
                                            agreement = updated
                                            FamilyTrustAndPairing.saveAgreement(context, updated)
                                        }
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
                                    FamilyOutbox.send(context, tok)
                                    statusMessage = "Guest Visit (${mins}m) QR & sync queued."
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = {
                                    gate.require("Start a guest visit") {
                                        val nowZ = java.time.ZonedDateTime.now()
                                        val target22 = nowZ.withHour(22).withMinute(0).withSecond(0)
                                        val end = if (target22.isAfter(nowZ)) target22 else target22.plusDays(1)
                                        val mins = java.time.Duration.between(nowZ, end).toMinutes().toInt().coerceAtLeast(30)
                                        dispatchGuest(mins)
                                    }
                                }) { Text("Today 22:00") }
                                OutlinedButton(onClick = {
                                    gate.require("Start a guest visit") {
                                        dispatchGuest(24 * 60)
                                    }
                                }) { Text("Tomorrow") }
                                OutlinedButton(onClick = {
                                    gate.require("Start a guest visit") {
                                        dispatchGuest(48 * 60)
                                    }
                                }) { Text("Weekend") }
                                OutlinedButton(onClick = {
                                    gate.require("Start a guest visit") {
                                        dispatchGuest(7 * 24 * 60)
                                    }
                                }) { Text("7 Days") }
                                OutlinedButton(onClick = {
                                    gate.require("End the guest visit") {
                                        val secretB32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return@require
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
                                        FamilyOutbox.send(context, tok)
                                        statusMessage = "End Guest Visit queued."
                                    }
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
                                gate.require("Show a pairing code") {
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
                                }
                            }) { Text("2-Min Pair Code") }
                            OutlinedButton(onClick = {
                                gate.require("Sync with the paired phone") {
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
                                }
                            }) { Text("Wi-Fi / BLE Sync") }
                        }
                        var relayEnabled by remember { mutableStateOf(RemoteRelayClient.isEnabled(context)) }
                        SwitchRow(
                            checked = relayEnabled,
                            onCheckedChange = { on ->
                                gate.require("Change away-from-home sync") {
                                    RemoteRelayClient.setEnabled(context, on)
                                    relayEnabled = on
                                    statusMessage = if (on) "Encrypted away-from-home relay enabled." else "Local Wi-Fi / BLE / QR only."
                                }
                            }
                        ) {
                            Text("Away-from-Home Sync (Encrypted Relay)", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(
                            text = "Hard Lock (Device Owner, optional): ${DeviceOwnerEnforcer.provisioningCommand(context)} (then turn Developer Options OFF).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (pairingOffer != null && secretsVisible) {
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
                                            gate.require("Turn on Device Owner protection") {
                                                scope.launch {
                                                    statusMessage = withContext(Dispatchers.IO) { switchProtection(context, dao, on = true) }
                                                    refreshState()
                                                }
                                            }
                                        }) { Text("Enable Guard") }
                                        OutlinedButton(onClick = {
                                            gate.require("Release Device Owner protection") {
                                                scope.launch {
                                                    statusMessage = withContext(Dispatchers.IO) { switchProtection(context, dao, on = false) }
                                                    refreshState()
                                                }
                                            }
                                        }) { Text("Release Hardening") }
                                    }
                                    OutlinedButton(onClick = {
                                        gate.require("Turn on full lockdown") {
                                            val ok = DeviceOwnerEnforcer.applyChildHardening(context, DeviceOwnerTier.FULL_KIOSK_CHILD)
                                            statusMessage = if (ok) {
                                                "Full lockdown is on: no factory reset, USB debugging, new users or VPN changes."
                                            } else {
                                                "Set a Quick PIN or pair a phone first, so that this can be undone."
                                            }
                                        }
                                    }) { Text("Full Lockdown") }
                                } else {
                                    Text(
                                        "Provision once via PC ADB (remove Google/Samsung accounts, Dual Apps & secondary users first):\n${DeviceOwnerEnforcer.provisioningCommand(context)}",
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
                                        gate.require("Export a backup") {
                                            if (backupPassphrase.length < 6) {
                                                statusMessage = "Enter a passphrase (6+ chars) before exporting."
                                            } else {
                                                OwnerSession.keepThroughPicker()
                                                exportBackupLauncher.launch("omniguard_backup.ombk")
                                            }
                                        }
                                    }) { Text("Export .ombk") }
                                    OutlinedButton(onClick = {
                                        gate.require("Restore a backup") {
                                            if (backupPassphrase.length < 6) {
                                                statusMessage = "Enter the passphrase (6+ chars) before restoring."
                                            } else {
                                                OwnerSession.keepThroughPicker()
                                                importBackupLauncher.launch(arrayOf("*/*"))
                                            }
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

private fun liveStatusText(action: EnforcementAction): String = when (action) {
    EnforcementAction.NONE -> "In use"
    EnforcementAction.WARNING_10M, EnforcementAction.WARNING_5M, EnforcementAction.WARNING_1M,
    EnforcementAction.WARNING_SUPPRESSED_PILL_ONLY -> "Time is almost up"
    EnforcementAction.SAVE_GRACE_ACTIVE -> "Two minutes to save"
    EnforcementAction.LOCKED_BUDGET_EXHAUSTED -> "Today's time is used up"
    EnforcementAction.LOCKED_SESSION_COOLDOWN -> "Taking a break"
}

@Composable
private fun RestrictedAppsLine(apps: List<String>) {
    if (apps.isEmpty()) {
        Text("No restricted apps synced yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Text("Restricted (${apps.size}): ${apps.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}
