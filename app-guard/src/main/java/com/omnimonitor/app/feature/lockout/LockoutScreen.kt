package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.ui.components.SwitchRow
import com.omnimonitor.app.core.notifications.NotificationAccess
import com.omniguard.app.PrivilegedShellExecutor
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.ui.components.AppIconCache
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.SegmentedPillTabs
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.components.VpnSlotDialog
import com.omnimonitor.app.core.database.AppDatabase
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt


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
    // Asked for by kind, so that other events cannot push them out of the list.
    val auditEvents by remember(dao) { dao.observeLockEventsOfTypes(ParentAuditTracker.AUDIT_EVENT_TYPES, 5) }
        .collectAsState(initial = emptyList())
    val latestAlert by remember(dao) { dao.observeLockEventsOfTypes(listOf(ParentAuditTracker.SUSPICIOUS), 1).map { it.firstOrNull() } }
        .collectAsState(initial = null)
    val firewall by com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.state.collectAsState()
    val gamingDomainPackEnabled = firewall.gamingDomainPackEnabled
    val vpnDnsSinkholeActive = firewall.isActive
    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) {
            WebFilterWatch.start(context)
        }
    }
    var askForVpnSlot by remember { mutableStateOf(false) }
    if (askForVpnSlot) {
        VpnSlotDialog(
            filterName = "the OmniGuard web filter",
            onConfirm = {
                WebGameBlocking.setSinkholeEnabled(context, true)
                WebFilterWatch.turnOnAgain(context)?.let(vpnPrepareLauncher::launch)
            },
            onDismiss = { askForVpnSlot = false }
        )
    }
    val liveBanner by GameLockoutCoordinator.liveBanner.collectAsState()
    val liveServiceRunning by GuardMonitorService.isRunning.collectAsState()
    val watcherRunning by UrlBarGamingWatcher.isRunning.collectAsState()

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
    var confirmingTotp by remember { mutableStateOf(false) }
    val newPin = remember { NewPinState() }
    var gameSearch by remember { mutableStateOf("") }
    var sleepEnabled by remember { mutableStateOf(GameLockoutCoordinator.sleepSchedule.enabled) }
    var studyEnabled by remember { mutableStateOf(GameLockoutCoordinator.studySchedule.enabled) }
    var mindfulPauseEnabled by remember { mutableStateOf(GameLockoutCoordinator.mindfulPauseEnabled) }
    /** The separate limit that is being made or changed, with null inside for a new one. */
    var editedLimit by remember { mutableStateOf<SeparateLimitEdit?>(null) }
    var limitableApps by remember { mutableStateOf<List<OtherApp>?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var lockKnown by remember { mutableStateOf(false) }
    val backup = rememberBackupActions {
        statusMessage = it
        // A file picker can stay open longer than the console stays unlocked, and then nobody would see the message here.
        if (sharedOnly && lockKnown && !noUnlockNeeded && !OwnerSession.isActive()) {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    var restoreNotice by remember { mutableStateOf(GuardBackup.notice(context)) }
    var showAdbSheet by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var autoSetChildAfterScan by remember { mutableStateOf(false) }
    var pendingRequests by remember { mutableStateOf(ParentCommandEngine.getPendingChildRequests(context)) }
    var familyChildren by remember { mutableStateOf(FamilyCommands.children(context)) }
    /** The phone the command buttons are for. Null means all of them. */
    var commandTarget by remember { mutableStateOf<String?>(null) }
    var access by remember(usageAccessGranted) { mutableStateOf(LiveAccess.read(context)) }
    val liveA11yEnabled = access.watcher
    val liveUsageGranted = access.usage
    val ignoringBatteryOpt = access.unrestrictedBattery
    val canDrawOverlays = access.overlay
    val isOwner = access.deviceOwner
    // Read again with each permission, when the guard starts or stops, and when the filter does.
    var setupPlan by remember(access, liveServiceRunning, firewall) {
        mutableStateOf(SetupPlan.load(context, access, liveServiceRunning))
    }
    LaunchedEffect(watcherRunning) {
        if (watcherRunning) {
            val accessNow = withContext(ScreenWork.dispatcher) { LiveAccess.read(context) }
            access = accessNow
            setupPlan = SetupPlan.load(context, accessNow, GuardMonitorService.isRunning.value)
        }
    }
    var testingLock by remember { mutableStateOf(false) }
    var lockTestProblem by remember { mutableStateOf<String?>(null) }
    /** Set with every change made here, so that the numbers at the top follow at once. */
    var changes by remember { mutableIntStateOf(0) }
    val today = rememberTimeToday(changes)
    /** Extra minutes that wait for a last look at where today's time went. */
    var reviewedMinutes by rememberSaveable { mutableStateOf<Int?>(null) }
    var choosesTime by rememberSaveable { mutableStateOf(false) }
    val offersParentMode = remember(deviceRole) { ParentModeManager.isOffered(context) }
    var limitedPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var ruleMembers by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }
    var showOtherApps by rememberSaveable { mutableStateOf(false) }
    var otherApps by remember { mutableStateOf<List<OtherApp>>(emptyList()) }
    val spotifyInstalled = remember { runCatching { context.packageManager.getPackageInfo(SPOTIFY, 0) }.isSuccess }
    var countOnlyYoutube by remember { mutableStateOf(GameLockoutCoordinator.isCountOnlyYoutubeEnabled(context)) }
    var blockShorts by remember { mutableStateOf(UrlBarGamingWatcher.loadShortsBlockingPref(context)) }
    var sleepStart by remember { mutableIntStateOf(GameLockoutCoordinator.sleepSchedule.startMinuteOfDay) }
    var sleepEnd by remember { mutableIntStateOf(GameLockoutCoordinator.sleepSchedule.endMinuteOfDay) }
    var showMoreRules by rememberSaveable { mutableStateOf(false) }
    var holidayGraceOn by remember { mutableStateOf(false) }
    var grayscaleWindDown by remember { mutableStateOf(false) }
    var canUseShell by remember { mutableStateOf(false) }
    var pinConfigured by remember { mutableStateOf(ParentCommandEngine.hasLocalParentPin(context)) }
    var editsPin by remember { mutableStateOf(false) }
    var launchPromptEnabled by remember { mutableStateOf(GameLaunchPromptManager.isEnabled(context)) }
    var idlePauseEnabled by remember { mutableStateOf(IdlePauseDetector.isEnabled(context)) }
    var wrapUpEnabled by remember { mutableStateOf(DailyWrapUpNotifier.isEnabled(context)) }
    var childSharesFingerprint by remember { mutableStateOf(ParentModeManager.isChildSharesFingerprint(context)) }
    var widgetFeedback by remember { mutableStateOf<String?>(null) }
    var zoneQuestion by remember { mutableStateOf(GuardZone.question(context)) }
    var zonePlanned by remember { mutableStateOf(GuardZone.planned(context)) }
    var showTechDiagnostics by remember { mutableStateOf(false) }
    var suspiciousDismissedVersion by remember { mutableIntStateOf(0) }
    val suspiciousAlert = remember(latestAlert, suspiciousDismissedVersion) {
        ParentAuditTracker.visibleAlert(context, latestAlert)
    }
    // What parents opened and when is for parents only. Without a PIN on this phone there is nobody to hide it from.
    val auditRows = remember(auditEvents, secretsVisible) {
        if (secretsVisible) ParentAuditTracker.auditRows(auditEvents) else emptyList()
    }

    /**
     * Some makers leave out a settings page. The main page always exists.
     * [isProtected]: false for a page that only closes while all of Settings is closed.
     */
    fun openSettings(intent: Intent, isProtected: Boolean = true) {
        fun start() {
            runCatching { context.startActivity(intent) }.onFailure {
                runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                statusMessage = "This phone has no direct page for that. Search for it in Settings."
            }
        }
        val closes = SelfProtection.isGuarding(context) && (
            isProtected || TamperTimeout.isActive() || SelfProtection.isLockedDown(context) || SelfProtection.settingsNeedPin(context)
            )
        if (!closes) return start()
        // Without the owner's window the protection would close the page again, sometimes only after the change there.
        gate.require("Open a page of Android Settings") {
            OwnerSession.keepThroughPicker()
            OwnerWindow.open(endsOnLeave = true)
            start()
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access = LiveAccess.read(context)
        statusMessage = if (granted) "Notifications are on." else "Notifications stay off. You can allow them here at any time."
    }

    val phonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        OwnerSession.onPickerResult()
        access = LiveAccess.read(context)
        setupPlan = SetupPlan.load(context, access, liveServiceRunning)
    }

    /** Android's own question when it can still be asked, otherwise the settings page. */
    fun allowNotifications() {
        val activity = context as? Activity
        if (NotificationAccess.canAsk(activity)) {
            NotificationAccess.markAsked(context)
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openSettings(NotificationAccess.settingsIntent(context), isProtected = false)
        }
    }

    /** The owner already chose the filter, so switching it on again needs no PIN. */
    fun fixWebFilter() {
        if (firewall.isActive && firewall.bypassedByPrivateDns) {
            statusMessage = "Open Private DNS there and choose Automatic."
            openSettings(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), isProtected = false)
        } else {
            WebFilterWatch.turnOnAgain(context)?.let(vpnPrepareLauncher::launch)
        }
    }

    val adminRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        OwnerSession.onPickerResult()
        access = LiveAccess.read(context)
    }

    /** Opens what the next step of the setup needs. Coming back from there reads everything again. */
    fun runSetupStep(step: SetupStep) {
        SetupProgress.markTried(context, step)
        // Each page is outside the app. Without this the parent would type the PIN again after every single step.
        if (step != SetupStep.SERVICE && step != SetupStep.PROOF) OwnerSession.keepThroughPicker()
        val own = Uri.parse("package:${context.packageName}")
        when (step) {
            SetupStep.RESTRICTED -> gate.require("Allow restricted settings") {
                OwnerSession.keepThroughPicker()
                SetupProgress.onRestrictedPageOpened(context)
                if (!OwnerWindow.openAppInfo(context)) statusMessage = "Open OmniGuard's App Info in Settings."
            }
            SetupStep.USAGE -> openSettings(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            SetupStep.WATCHER -> openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            SetupStep.OVERLAY ->
                openSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, own).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            SetupStep.BATTERY -> openSettings(BatteryRequest.intent(context))
            SetupStep.MAKER -> gate.require("Open the battery settings") {
                OwnerSession.keepThroughPicker()
                OwnerWindow.open(endsOnLeave = true)
                OemCompatibilityRegistry.openOemAutostartOrBatterySettings(context)
            }
            SetupStep.SERVICE -> GameLockoutCoordinator.startEnforcementService(context)
            SetupStep.NOTIFICATIONS -> allowNotifications()
            SetupStep.CALLS -> phonePermission.launch(android.Manifest.permission.READ_PHONE_STATE)
            SetupStep.APP_UPDATES -> openSettings(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            SetupStep.WEB_FILTER -> fixWebFilter()
            SetupStep.DEVICE_ADMIN -> gate.require("Turn on uninstall protection") {
                OwnerSession.keepThroughPicker()
                OwnerWindow.open(endsOnLeave = true)
                runCatching { adminRequest.launch(SelfProtection.requestAdminIntent(context)) }
                    .onFailure { OwnerSession.onPickerResult() }
            }
            SetupStep.PROOF -> scope.launch {
                testingLock = true
                try {
                    lockTestProblem = LockSelfTest.run(context.applicationContext).takeIf { !it.passed }?.message
                } finally {
                    testingLock = false
                }
                setupPlan = SetupPlan.load(context, access, liveServiceRunning)
            }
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
            newPin.clear()
        }
    }

    suspend fun refreshState() {
        val accessNow = LiveAccess.read(context)
        access = accessNow
        setupPlan = SetupPlan.load(context, accessNow, GuardMonitorService.isRunning.value)
        withContext(ScreenWork.dispatcher) {
            val defaultRule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            discoveredGames = GameLockoutCoordinator.discoverInstalledGames(context, defaultRule.ruleId)
            activeSuspensions = dao.getActiveSuspensions()
            activePipJournals = dao.getActivePipJournals()
            totpConfig = dao.getTotpConfig()
            noUnlockNeeded = OwnerAuth.needsNoUnlock(context, dao)
            val nowUtc = TrustedTimeClock.now().trustedUtcMs
            usageToday = UsageSessionAggregator.today(dao, defaultRule, nowUtc)
            lockKnown = true
            holidayGraceOn = GrantsLedger.allowance(context, defaultRule, TrustedTimeClock.now(context = context).trustedUtcMs)
                .holidayGraceMinutes > 0
            zoneQuestion = GuardZone.question(context)
            pendingRequests = ParentCommandEngine.getPendingChildRequests(context)
            familyChildren = FamilyCommands.children(context)
            if (familyChildren.none { it.tag == commandTarget }) commandTarget = null
            zonePlanned = GuardZone.planned(context)
            pinConfigured = ParentCommandEngine.hasLocalParentPin(context)
            childSharesFingerprint = ParentModeManager.isChildSharesFingerprint(context)
            GuardWidgetProvider.requestUpdate(context)
            ruleMembers = dao.observeRules().first().associate { rule ->
                rule.ruleId to dao.getMembersForRule(rule.ruleId).filter { !it.excluded }.mapTo(mutableSetOf()) { it.packageName }
            }
            limitedPackages = ruleMembers[defaultRule.ruleId].orEmpty()
            canUseShell = PrivilegedShellExecutor.isAvailable()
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
        changes++
    }

    // Call only from inside gate.require.
    fun sendCommand(type: ParentCommandType, minutes: Int, done: String, tag: String? = commandTarget, ttlMs: Long? = null): Boolean =
        when (val sent = FamilyCommands.send(context, type, minutes, tag, ttlMs)) {
            is SentCommand.Queued -> {
                generatedCommandToken = sent.token
                statusMessage = done
                true
            }
            is SentCommand.Refused -> {
                statusMessage = sent.reason
                false
            }
        }

    LaunchedEffect(Unit) { refreshState() }

    val partnerMode = totpConfig?.partnerMode == true
    val mainRule = rules.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }
    val mainUsage = ruleUsage[GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID]
    val budgetMin = (mainRule?.dailyBudgetMs ?: 0L) / 60_000L
    val weekendOnly = mainRule?.weekendOnly == true

    val secureScreen = partnerMode || generatedCommandToken != null || showQrScanner || ownerUnlocked ||
        pendingTotpSecret != null || recoveryCodesToSave.isNotEmpty()
    SecureWindowEffect(secureScreen)

    // Call only from inside gate.require.
    suspend fun applyQuickPreset(minutes: Int, enable: Boolean, weekends: Boolean = false) {
        withContext(ScreenWork.dispatcher) {
            // Read the rule again: it may have changed while the PIN dialog was open.
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            dao.upsertRule(
                rule.copy(
                    dailyBudgetMs = minutes * 60_000L,
                    weekendOnly = weekends,
                    enabled = enable,
                    updatedAtUtc = System.currentTimeMillis()
                )
            )
        }
        if (enable) GameLockoutCoordinator.startEnforcementService(context)
        statusMessage = when {
            !enable -> "Limits are off until you turn them on again."
            weekends && LiveAccess.read(context).usage -> "Weekends only: ${WeekendPool.SUMMARY}."
            !LiveAccess.read(context).usage -> "The limit is saved, but nothing is counted until Usage Access is allowed."
            else -> "The limit is ${minutesLabel(minutes)} a day."
        }
        refreshState()
    }

    // Call only from inside gate.require. The daily limit stays as it is and is back after the daily reset.
    suspend fun setPausedToday(pause: Boolean) {
        withContext(ScreenWork.dispatcher) {
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            if (!rule.enabled) dao.upsertRule(rule.copy(enabled = true, updatedAtUtc = System.currentTimeMillis()))
            if (pause) {
                GrantsLedger.lockNow(context, rule, 0, TrustedTimeClock.now(context = context).trustedUtcMs, "owner")
            } else {
                GrantsLedger.endLockNow(context, rule.ruleId)
            }
        }
        GameLockoutCoordinator.startEnforcementService(context)
        statusMessage = if (pause) "Games are paused for the rest of today. A Quick Pass or Parent Mode opens them earlier." else "Games follow the daily limit again."
        refreshState()
    }

    /** Ending Parent Mode needs no PIN. Call the start only from inside gate.require. */
    suspend fun switchParentMode(start: Boolean) {
        withContext(ScreenWork.dispatcher) {
            if (start) ParentModeManager.startForOwner(context, OwnerSession.unlock) else ParentModeManager.endNow(context)
        }
        statusMessage = if (start) "Parent Mode is on. ${ParentModeManager.HOW_IT_ENDS}" else "Parent Mode is off. Limits work again."
        refreshState()
    }

    fun addTime(minutes: Int) = gate.require("Add ${minutesLabel(minutes)} for today") {
        scope.launch {
            val (result, now) = withContext(ScreenWork.dispatcher) {
                val result = ExtraTime.add(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, minutes, "console", OwnerSession.unlock)
                if (!result.isFull) {
                    GameLockoutCoordinator.releaseAllLocks(context)
                    GameLockoutCoordinator.tickEnforcement(context)
                }
                result to TimeToday.load(context)
            }
            statusMessage = when {
                result.isFull -> ExtraTime.FULL
                now.closedBy != null -> "Added ${minutesLabel(minutes)} for today, but ${now.closedBy} still keeps games closed. A Quick Pass opens them now."
                else -> "Added ${minutesLabel(minutes)}. ${formatUsageDuration(result.leftMs)} left today."
            }
            refreshState()
        }
    }

    fun givePass(minutes: Int) = gate.require("Open everything for ${minutesLabel(minutes)}") {
        scope.launch {
            withContext(ScreenWork.dispatcher) {
                startQuickPass(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, minutes, "console", OwnerSession.unlock)
            }
            statusMessage = "Everything is open for ${minutesLabel(minutes)}."
            refreshState()
        }
    }

    // Call only from inside gate.require.
    fun setLimited(packages: List<String>, limited: Boolean, name: String) {
        scope.launch {
            withContext(ScreenWork.dispatcher) {
                packages.forEach {
                    GameLockoutCoordinator.setAppPoolMembership(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, it, limited)
                }
            }
            refreshState()
            statusMessage = when {
                limited && packages.none { it in limitedPackages } -> "$name cannot be limited, because the phone needs it."
                limited -> "$name: limited."
                else -> "$name: no limit."
            }
        }
    }

    // Call only from inside gate.require.
    fun setSleepWindow(startMin: Int, endMin: Int) {
        GameLockoutCoordinator.setSleepWindow(context, startMin, endMin)
        sleepStart = startMin
        sleepEnd = endMin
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

    if (choosesTime) {
        ChooseTimeDialog(
            closedBy = today?.closedBy,
            onAdd = {
                choosesTime = false
                reviewedMinutes = it
            },
            onPass = {
                choosesTime = false
                givePass(it)
            },
            onDismiss = { choosesTime = false }
        )
    }
    reviewedMinutes?.let { minutes ->
        ExtraTimeReviewDialog(
            minutes = minutes,
            ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
            closedBy = today?.closedBy,
            onConfirm = {
                reviewedMinutes = null
                addTime(minutes)
            },
            onDismiss = { reviewedMinutes = null }
        )
    }
    LaunchedEffect(editedLimit != null) {
        if (editedLimit != null) limitableApps = limitableApps(context)
    }
    editedLimit?.let { edit ->
        SeparateLimitDialog(
            rule = edit.rule,
            members = edit.rule?.let { ruleMembers[it.ruleId] }.orEmpty(),
            apps = limitableApps,
            onSave = { draft ->
                gate.require("Save the limit for ${draft.name}") {
                    editedLimit = null
                    scope.launch {
                        withContext(ScreenWork.dispatcher) { SeparateLimits.save(context, draft) }
                        GameLockoutCoordinator.startEnforcementService(context)
                        statusMessage = "${draft.name}: ${minutesLabel(draft.minutes)} a day, counted from now on."
                        refreshState()
                    }
                }
            },
            onDismiss = { editedLimit = null }
        )
    }
    // Last, so that the question for the PIN lies on top of every other dialog.
    OwnerGateDialog(gate)

    LaunchedEffect(selectedTab) {
        if (selectedTab == 1 && otherApps.isEmpty()) otherApps = withContext(ScreenWork.dispatcher) { findOtherApps(context) }
    }

    if (showQrScanner) {
        QrScannerDialog(
            title = "Scan a QR code",
            hint = "Scan the code that the other phone shows.",
            onScanned = { raw ->
                scope.launch {
                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                    val outcome = withContext(ScreenWork.dispatcher) {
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
                                withContext(ScreenWork.dispatcher) {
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
                        is QrFamilyOutcome.Superseded -> {
                            statusMessage = outcome.message
                        }
                        is QrFamilyOutcome.ChildRequestReceived -> {
                            ParentCommandEngine.savePendingChildRequest(context, outcome.request)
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "OmniGuard", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            when {
                !lockKnown || noUnlockNeeded -> Unit
                ownerUnlocked -> TextButton(onClick = {
                    OwnerSession.clear()
                    statusMessage = "Locked. Changes need the PIN again."
                }) { Text("Lock Console") }
                else -> Button(onClick = { gate.require("Unlock the console") {} }) { Text("Unlock") }
            }
        }

        // Pinned, so that switching works wherever the list is scrolled to.
        SegmentedPillTabs(
            tabs = tabs,
            selectedIndex = selectedTab,
            onSelect = { selectedTab = it }
        )

        statusMessage?.let { message ->
            LaunchedEffect(message) {
                kotlinx.coroutines.delay(8_000L + message.length * 60L)
                statusMessage = null
            }
            MessageBar(message) { statusMessage = null }
        }

        val attention = buildList {
            if (recoveryCodesToSave.isNotEmpty()) add(AttentionItem("Save your recovery codes") {
                if (secretsVisible) {
                    RecoveryCodesPanel(recoveryCodesToSave, "I Saved Them") { OwnerSetupSecrets.markRecoveryCodesSaved() }
                } else {
                    Text("They open OmniGuard if you forget your PIN.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { gate.require("Show new recovery codes") {} }) { Text("Show") }
                }
            })
            suspiciousAlert?.let { alert ->
                add(AttentionItem("Suspicious PIN activity") {
                    if (secretsVisible) {
                        Text(
                            alert.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = {
                            gate.require("Dismiss suspicious PIN alert", isReview = true) {
                                ParentAuditTracker.dismissSuspiciousAlert(context, alert.timestampUtc)
                                suspiciousDismissedVersion++
                            }
                        }) { Text("Dismiss") }
                    } else {
                        TextButton(onClick = { gate.require("See what happened", isReview = true) {} }) { Text("See What Happened") }
                    }
                })
            }
            if (setupPlan.isVisible) add(AttentionItem(setupTitle(setupPlan)) {
                SetupPlanContent(
                    plan = if (setupPlan.next == SetupStep.WATCHER && UrlBarGamingWatcher.isServiceEnabled(context) && !watcherRunning) {
                        setupPlan.copy(note = "Finishing Accessibility setup…")
                    } else setupPlan,
                    busy = testingLock, problem = lockTestProblem,
                    onStep = ::runSetupStep,
                    onDone = { step ->
                        if (step == SetupStep.MAKER) SetupProgress.setMakerDone(context) else SetupProgress.setProofDone(context)
                        setupPlan = SetupPlan.load(context, access, liveServiceRunning)
                    }
                )
            })
            // One tap is enough for this one, so it does not wait for its turn in the setup.
            if (!access.notifications && setupPlan.next != SetupStep.NOTIFICATIONS) add(AttentionItem("Notifications are off") {
                Text(SetupStep.NOTIFICATIONS.why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { allowNotifications() }) { Text(SetupStep.NOTIFICATIONS.button) }
            })
            openGap?.let { gap ->
                add(AttentionItem("Limits were off for a while") {
                    val maker = remember { OemCompatibilityRegistry.evaluate() }
                    Text(gap.describe() + ".", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "So that it does not happen again: ${maker.recommendedAction}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            gate.require("Open the battery settings") {
                                OwnerWindow.open(endsOnLeave = true)
                                OwnerSession.keepThroughPicker()
                                OemCompatibilityRegistry.openOemAutostartOrBatterySettings(context)
                            }
                        }) { Text("Open Settings") }
                        TextButton(onClick = {
                            gate.require("Clear this warning") {
                                ProtectionHeartbeat.dismissGap(context)
                                openGap = null
                            }
                        }) { Text("Got It") }
                    }
                })
            }
            if (zoneQuestion != null || zonePlanned != null) add(AttentionItem("Time zone of the limits") {
                val asked = zoneQuestion
                if (asked == null) {
                    Text("Limits change to $zonePlanned at the next daily reset.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(
                        "You are in a new time zone. Use ${GuardZone.name(asked)} for limits? It starts with the next daily reset.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            gate.require("Change the time zone of the limits") {
                                scope.launch {
                                    GuardZone.use(context, asked, TrustedTimeClock.now(context = context).trustedUtcMs)
                                    refreshState()
                                }
                            }
                        }) { Text("Use It") }
                        OutlinedButton(onClick = {
                            gate.require("Keep the time zone of the limits") {
                                GuardZone.keep(context, asked)
                                zoneQuestion = null
                            }
                        }) { Text("Keep ${GuardZone.id(context)}") }
                    }
                }
            })
            restoreNotice?.let { notice ->
                add(AttentionItem("Backup restored") {
                    RestoreNoticeContent(notice)
                    TextButton(onClick = {
                        gate.require("Close this list") {
                            GuardBackup.dismissNotice(context)
                            restoreNotice = null
                        }
                    }) { Text("Done") }
                })
            }
            if (!isChildLocked && needsBackupBeforeRelease(backup.lastExportUtc)) add(AttentionItem("No backup yet") {
                Text(
                    "This is a test version. Android removes it with all settings before the final version can be installed.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(onClick = { selectedTab = 3 }) { Text("Open Backup") }
            })
        }

        val listState = rememberLazyListState()
        // New codes are shown only once, so they come into view wherever they were made.
        LaunchedEffect(recoveryCodesToSave.isNotEmpty(), selectedTab) {
            listState.scrollToItem(0)
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
        if (selectedTab != 0 && recoveryCodesToSave.isNotEmpty()) item(key = "codes") { AttentionStrip(attention.take(1)) }

        when (selectedTab) {
            // TAB 0: OVERVIEW
            0 -> {
                // One card only, and two items with the same key would stop the app.
                val attentionFirst = recoveryCodesToSave.isNotEmpty() || suspiciousAlert != null
                if (attentionFirst) {
                    item(key = "attention") { AttentionStrip(attention) }
                }
                item(key = "hero") {
                    TimeHero(today, forChild = false) {
                        liveBanner?.let {
                            Text(
                                "${GameLockoutCoordinator.getHumanAppLabel(context, it.packageName)} • ${liveStatusText(it.action)}",
                                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium
                            )
                        }
                        if (auditRows.isNotEmpty()) {
                            androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
                            Text(
                                "Recent Parent & Extra Time Activity",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            auditRows.forEach { row ->
                                Text(
                                    "${row.timeLabel} · ${row.title}" + if (row.detail.isBlank()) "" else ": ${row.detail}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (row.isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        SwitchRow(
                            checked = mainRule?.enabled == true,
                            onCheckedChange = { on ->
                                gate.require(if (on) "Turn limits on" else "Turn limits off") {
                                    scope.launch { applyQuickPreset(budgetMin.toInt(), on, weekendOnly) }
                                }
                            }
                        ) {
                            SwitchLabel("Limits", if (mainRule == null) null else if (mainRule.enabled) WeekendPool.describe(mainRule) else "Off until you turn them on again")
                        }
                        val streak = mainUsage?.streak
                        if (streak != null && streak.streakDays > 0) {
                            StatusPill(
                                text = if (streak.streakDays == 1) "1 day within the limit" else "${streak.streakDays} days in a row within the limit",
                                tone = StatusTone.GOOD
                            )
                        }
                    }
                }
                if (!attentionFirst && attention.isNotEmpty()) item(key = "attention") { AttentionStrip(attention) }
                item(key = "usage") {
                    UsageTimeCard(usageToday) {
                        OutlinedButton(onClick = { usageOpen = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(SEE_WHEN_AND_WHERE)
                        }
                    }
                }
            }

            // TAB 1: APPS
            1 -> {
                item {
                    OutlinedTextField(
                        value = gameSearch,
                        onValueChange = { gameSearch = it },
                        label = { Text("Search all apps") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val query = gameSearch.trim()
                fun matches(label: String, pkg: String) =
                    query.isEmpty() || label.contains(query, ignoreCase = true) || pkg.contains(query, ignoreCase = true)
                if (query.isEmpty()) item(key = "media") {
                    GroupedSection(title = "Videos, music and websites") {
                        SwitchRow(checked = YOUTUBE in limitedPackages, onCheckedChange = { on ->
                            gate.require("Change whether YouTube is limited") { setLimited(listOf(YOUTUBE), on, "YouTube") }
                        }) { SwitchLabel("YouTube", "In the app and in browsers") }
                        if (YOUTUBE in limitedPackages) {
                            SwitchRow(checked = countOnlyYoutube, onCheckedChange = { on ->
                                gate.require("Change how YouTube is counted") {
                                    countOnlyYoutube = on
                                    GameLockoutCoordinator.setCountOnlyYoutubeEnabled(context, on)
                                    statusMessage = if (on) "YouTube uses up time, but is never closed." else "YouTube closes when the time is up."
                                }
                            }) { SwitchLabel("Count YouTube, but never close it", "For learning videos") }
                        }
                        SwitchRow(checked = blockShorts, onCheckedChange = { on ->
                            gate.require("Change Shorts blocking") {
                                blockShorts = on
                                UrlBarGamingWatcher.setShortsBlockingEnabled(context, on)
                                statusMessage = if (on) "YouTube Shorts are blocked." else "YouTube Shorts are allowed."
                            }
                        }) { SwitchLabel("Block YouTube Shorts", "Other YouTube videos still play") }
                        if (spotifyInstalled) SwitchRow(checked = SPOTIFY in limitedPackages, onCheckedChange = { on ->
                            gate.require("Change whether Spotify is limited") { setLimited(listOf(SPOTIFY), on, "Spotify") }
                        }) { SwitchLabel("Spotify") }
                        SwitchRow(checked = gamingDomainPackEnabled, onCheckedChange = { on ->
                            gate.require("Change web game limits") { WebGameBlocking.setEnabled(context, on) }
                        }) { SwitchLabel("Limit game websites", WebGameBlocking.inAppPagesNote(firewall) ?: "Such as poki.com, in any browser") }
                        SwitchRow(checked = vpnDnsSinkholeActive, onCheckedChange = { enable ->
                            gate.require(if (enable) "Turn on the web filter" else "Turn off the web filter") {
                                if (enable) {
                                    if (android.net.VpnService.prepare(context) != null) {
                                        askForVpnSlot = true
                                    } else {
                                        WebGameBlocking.setSinkholeEnabled(context, true)
                                        WebFilterWatch.start(context)
                                    }
                                } else {
                                    val stopIntent = Intent(context, com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService::class.java).apply {
                                        action = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.ACTION_STOP
                                    }
                                    WebGameBlocking.setSinkholeEnabled(context, false)
                                    context.startService(stopIntent)
                                }
                            }
                        }) {
                            SwitchLabel(
                                "Web filter inside other apps",
                                if (firewall.isActive && firewall.bypassedByPrivateDns) {
                                    "Private DNS in Android's network settings goes around this filter. Set it to Automatic."
                                } else if (firewall.dnsSinkholePaused) {
                                    "Paused while apps are blocked from the internet."
                                } else {
                                    "For pages that open inside apps such as Telegram or Discord. Android shows a key symbol while it is on."
                                }
                            )
                        }
                    }
                }
                val shown = discoveredGames.filter { (query.isNotEmpty() || it.packageName !in MEDIA_PACKAGES) && matches(it.label, it.packageName) }
                for ((title, group, limits) in listOf(
                    Triple("Limited", shown.filter { it.includedInPool }, false), Triple("Games without a limit", shown.filter { !it.includedInPool }, true)
                )) {
                    if (group.isEmpty()) continue
                    item(key = title) {
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "$title (${group.size})", style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)
                            )
                            if (group.size > 1) TextButton(onClick = {
                                gate.require(if (limits) "Limit ${group.size} apps" else "Stop limiting ${group.size} apps") {
                                    setLimited(group.map { it.packageName }, limits, "${group.size} apps")
                                }
                            }) { Text(if (limits) "Limit All" else "Limit None") }
                        }
                    }
                    items(group, key = { it.packageName }) { game ->
                        AppLimitRow(
                            game.label, game.packageName, checked = game.includedInPool,
                            note = "Looks like a game from a website. Turn it on if it is one."
                                .takeIf { game.classification == GameClassification.PWA_HEURISTIC_CANDIDATE },
                            onChange = { on ->
                                gate.require("Change which apps are limited") { setLimited(listOf(game.packageName), on, game.label) }
                            }
                        )
                    }
                }
                if (query.isEmpty() && !showOtherApps) item(key = "other") {
                    OutlinedButton(onClick = { showOtherApps = !showOtherApps }, modifier = Modifier.fillMaxWidth()) {
                        Text("Limit Another App")
                    }
                } else {
                    val known = discoveredGames.mapTo(mutableSetOf()) { it.packageName }
                    val others = otherApps.filter { it.packageName !in known && it.packageName !in MEDIA_PACKAGES && matches(it.label, it.packageName) }
                    item(key = "other") {
                        Text(
                            when {
                                others.isNotEmpty() -> "Other apps (${others.size})"
                                shown.isNotEmpty() -> ""
                                else -> "No app found. Calls, messages, banking and Android's own apps are never limited."
                            },
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                    items(others, key = { it.packageName }) { app ->
                        AppLimitRow(app.label, app.packageName, checked = false, note = null, onChange = { on ->
                            gate.require("Change which apps are limited") { setLimited(listOf(app.packageName), on, app.label) }
                        })
                    }
                }
            }

            // TAB 2: RULES
            2 -> {
                item {
                    GroupedSection(title = "Play time") {
                        ChoiceRow(
                            selected = mainRule?.enabled == true && !weekendOnly,
                            onSelect = {
                                gate.require("Use the same limit every day") { scope.launch { applyQuickPreset(budgetMin.toInt().coerceAtLeast(5), true) } }
                            },
                            title = "Every day", detail = "The same limit each day, for all games and limited apps together."
                        )
                        // Weekends have fixed times, so choosing minutes here would quietly switch back to every day.
                        if (!weekendOnly) MinuteChips(listOf(30, 45, 60, 90, 120), budgetMin.toInt().takeIf { mainRule?.enabled == true }) { minutes ->
                            gate.require("Set the daily limit to ${minutesLabel(minutes)}") { scope.launch { applyQuickPreset(minutes, true) } }
                        }
                        ChoiceRow(
                            selected = mainRule?.enabled == true && weekendOnly,
                            onSelect = {
                                gate.require("Allow games only on weekends") { scope.launch { applyQuickPreset(budgetMin.toInt(), true, weekends = true) } }
                            },
                            title = "Weekends only", detail = WeekendPool.SUMMARY
                        )
                        if (mainRule?.enabled == false) {
                            Text("Limits are off now. Choosing one of these turns them on.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    GroupedSection(title = "Times without games") {
                        SwitchRow(checked = sleepEnabled, onCheckedChange = { on ->
                            gate.require(if (on) "Turn on Night Quiet" else "Turn off Night Quiet") {
                                sleepEnabled = on
                                GameLockoutCoordinator.setScheduleEnabled(context, "sleep", on)
                            }
                        }) { SwitchLabel("Night Quiet", "Games stay closed from ${GameLockoutCoordinator.formatMinuteOfDay(sleepStart)} to ${GameLockoutCoordinator.formatMinuteOfDay(sleepEnd)}") }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SLEEP_TIMES.forEach { (startMin, endMin) ->
                                FilterChip(
                                    selected = sleepStart == startMin && sleepEnd == endMin,
                                    onClick = { gate.require("Change the Night Quiet hours") { setSleepWindow(startMin, endMin) } },
                                    label = { Text("${GameLockoutCoordinator.formatMinuteOfDay(startMin)}–${GameLockoutCoordinator.formatMinuteOfDay(endMin)}", maxLines = 1) }
                                )
                            }
                        }
                        SwitchRow(checked = studyEnabled, onCheckedChange = { on ->
                            gate.require(if (on) "Turn on study time" else "Turn off study time") {
                                studyEnabled = on
                                GameLockoutCoordinator.setScheduleEnabled(context, "study", on)
                            }
                        }) { SwitchLabel("Study time", "Games stay closed from 09:00 to 12:00") }
                    }
                }
                item {
                    GroupedSection(title = "Reminders") {
                        SwitchRow(checked = launchPromptEnabled, onCheckedChange = { on ->
                            gate.require("Change the question before a game") {
                                launchPromptEnabled = on
                                GameLaunchPromptManager.setEnabled(context, on)
                            }
                        }) {
                            SwitchLabel(
                                "Show the time left before a game starts",
                                "Works after \"Display over other apps\" is allowed in the setup.".takeIf { !canDrawOverlays && !liveA11yEnabled }
                            )
                        }
                        SwitchRow(checked = mindfulPauseEnabled, onCheckedChange = { on ->
                            gate.require("Change the pause before a game") {
                                mindfulPauseEnabled = on
                                GameLockoutCoordinator.setMindfulPauseEnabled(context, on)
                            }
                        }) { SwitchLabel("10-second pause before a game", "A breath to decide whether to play") }
                        SwitchRow(checked = wrapUpEnabled, onCheckedChange = { on ->
                            gate.require("Change the daily wrap-up") {
                                wrapUpEnabled = on
                                DailyWrapUpNotifier.setEnabled(context, on)
                                if (on && !access.notifications) allowNotifications()
                            }
                        }) {
                            SwitchLabel(
                                "Evening summary",
                                if (access.notifications) "A quiet notification after ${DailyWrapUpNotifier.FIRST_HOUR}:00"
                                else "Notifications are off, so it cannot appear"
                            )
                        }
                        OutlinedButton(onClick = { pinWidget() }, modifier = Modifier.fillMaxWidth()) { Text("Add Home Screen Widget") }
                        widgetFeedback?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        SwitchRow(checked = idlePauseEnabled, onCheckedChange = { on ->
                            gate.require("Change idle pause for untouched games") {
                                idlePauseEnabled = on
                                IdlePauseDetector.setEnabled(context, on)
                            }
                        }) {
                            SwitchLabel(
                                "Pause timer if a game is left untouched (2m)",
                                "Asks \"Still playing?\" first. Only for apps that Android calls games"
                            )
                        }
                    }
                }
                item {
                    MoreSection("More options", "Exact times, holidays, study timer and separate limits", showMoreRules) { showMoreRules = !showMoreRules }
                }
                if (showMoreRules) {
                    item {
                        GroupedSection(title = "Exact times") {
                            if (weekendOnly) {
                                TitleAndNote("Play time: weekends only", "${WeekendPool.SUMMARY}. For another time, choose Every day above.")
                            } else {
                                var minutes by remember(budgetMin) { mutableFloatStateOf(budgetMin.coerceIn(5, 240).toFloat()) }
                                TimeSlider("Limit per day", minutesLabel(minutes.toInt()), minutes, 5f..240f, 5) { minutes = it }
                                OutlinedButton(
                                    enabled = minutes.toLong() != budgetMin,
                                    onClick = { gate.require("Set the daily limit to ${minutesLabel(minutes.toInt())}") { scope.launch { applyQuickPreset(minutes.toInt(), true) } } },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Use ${minutesLabel(minutes.toInt())} Every Day") }
                            }
                            // Evening hours after midnight continue past 24, so that the slider runs in one direction.
                            var start by remember(sleepStart) { mutableFloatStateOf((if (sleepStart < 12 * 60) sleepStart + 1440 else sleepStart).toFloat()) }
                            var end by remember(sleepEnd) { mutableFloatStateOf(sleepEnd.toFloat()) }
                            val startMin = start.toInt() % 1440
                            TimeSlider("Night Quiet starts", GameLockoutCoordinator.formatMinuteOfDay(startMin), start, 18 * 60f..25 * 60f, 15) { start = it }
                            TimeSlider("Night Quiet ends", GameLockoutCoordinator.formatMinuteOfDay(end.toInt()), end, 4 * 60f..11 * 60f, 15) { end = it }
                            OutlinedButton(
                                enabled = startMin != sleepStart || end.toInt() != sleepEnd,
                                onClick = { gate.require("Change the Night Quiet hours") { setSleepWindow(startMin, end.toInt()) } },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Use These Night Hours") }
                        }
                    }
                    item {
                        GroupedSection(title = "Holidays and study") {
                            SwitchRow(checked = holidayGraceOn, onCheckedChange = { enabled ->
                                gate.require("Change the holiday bonus") {
                                    val mins = if (enabled) 30 else 0
                                    holidayGraceOn = enabled
                                    scope.launch {
                                        withContext(ScreenWork.dispatcher) {
                                            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
                                            GrantsLedger.setHolidayGrace(
                                                context, rule, mins, TrustedTimeClock.now(context = context).trustedUtcMs, "owner"
                                            )
                                        }
                                        refreshState()
                                    }
                                    if (deviceRole == DeviceRole.ADULT_PARENT) {
                                        FamilyCommands.send(context, ParentCommandType.SET_HOLIDAY_GRACE, mins, tag = null)
                                    }
                                    statusMessage = if (enabled) "30 extra minutes a day for ${GrantsLedger.HOLIDAY_GRACE_DAYS} days." else "The holiday bonus is off."
                                }
                            }) { SwitchLabel("Holiday bonus", "30 extra minutes a day for the next ${GrantsLedger.HOLIDAY_GRACE_DAYS} days") }
                            TitleAndNote("Study timer", "Closes games and limited apps for a while, starting now.")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(25, 45, 60).forEach { sprintMin ->
                                    OutlinedButton(onClick = {
                                        gate.require("Start a study timer") {
                                            scope.launch {
                                                val applied = withContext(ScreenWork.dispatcher) { GameLockoutCoordinator.startStudySprint(context, sprintMin) }
                                                statusMessage = "Study time for ${applied}m. A Quick Pass ends it earlier."
                                                refreshState()
                                            }
                                        }
                                    }) { Text("$sprintMin min", maxLines = 1) }
                                }
                                TextButton(onClick = {
                                    gate.require("Stop the study timer") {
                                        scope.launch {
                                            withContext(ScreenWork.dispatcher) { GameLockoutCoordinator.stopStudySprint(context) }
                                            statusMessage = "The study timer is off."
                                            refreshState()
                                        }
                                    }
                                }) { Text("Stop") }
                            }
                            if (canUseShell) SwitchRow(checked = grayscaleWindDown, onCheckedChange = { on ->
                                gate.require("Change the grey screen") {
                                    scope.launch(Dispatchers.IO) {
                                        val ok = DeviceOwnerEnforcer.setGrayscaleWindDown(on)
                                        withContext(Dispatchers.Main) {
                                            if (ok) grayscaleWindDown = on
                                            else statusMessage = "Android refused this change."
                                        }
                                    }
                                }
                            }) { SwitchLabel("Grey screen", "Takes the colors away, so the phone is less tempting") }
                            // It is signed for a second phone, which the shared flavor does not have.
                            if (!sharedOnly) OutlinedButton(
                                onClick = {
                                    gate.require("Create a check-in QR code") {
                                        val b = ParentCommandEngine.getPairedSecretBase32(context)
                                        if (b == null) {
                                            statusMessage = "Pair the two phones first, in the Family tab."
                                        } else {
                                            generatedCommandToken = ParentCommandEngine.signCommand(
                                                TotpEngine.decodeBase32(b),
                                                ParentCommandType.LOCK_NOW,
                                                GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                0,
                                                ParentCommandEngine.nextParentSequence(context),
                                                TrustedTimeClock.now().trustedUtcMs
                                            ).toTokenString()
                                            statusMessage = "The code is ready in the Family tab. Scanning it pauses games."
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("QR Code That Pauses Games") }
                        }
                    }
                    item {
                        GroupedSection(title = "Separate limits") {
                            TitleAndNote(
                                "A limit of their own for some apps",
                                "For example 20 minutes of one game. An app that is also limited under Apps closes when either time is up."
                            )
                            OutlinedButton(onClick = { editedLimit = SeparateLimitEdit(null) }, modifier = Modifier.fillMaxWidth()) {
                                Text("New Separate Limit")
                            }
                        }
                    }
                    items(rules.filter { it.ruleId != GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }, key = { it.ruleId }) { rule ->
                        val usedRuleMin = (ruleUsage[rule.ruleId]?.today?.usedMs ?: 0L) / 60_000L
                        val members = ruleMembers[rule.ruleId].orEmpty()
                        GroupedSection {
                            SwitchRow(
                                checked = rule.enabled,
                                onCheckedChange = { on ->
                                    gate.require(if (on) "Turn on ${rule.name}" else "Turn off ${rule.name}") {
                                        scope.launch {
                                            withContext(ScreenWork.dispatcher) {
                                                dao.upsertRule(rule.copy(enabled = on, updatedAtUtc = System.currentTimeMillis()))
                                            }
                                            refreshState()
                                        }
                                    }
                                }
                            ) {
                                SwitchLabel(
                                    rule.name,
                                    if (members.isEmpty()) "No apps chosen yet, so nothing is limited"
                                    else "${usedRuleMin}m used • ${WeekendPool.describe(rule)}"
                                )
                            }
                            if (members.isNotEmpty()) {
                                val names = remember(members) { members.map { GameLockoutCoordinator.getHumanAppLabel(context, it) }.sorted() }
                                Text(names.joinToString(", "), style = MaterialTheme.typography.bodyMedium)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { editedLimit = SeparateLimitEdit(rule) }) {
                                    Text(if (members.isEmpty()) "Choose Apps" else "Change Apps or Time")
                                }
                                TextButton(onClick = {
                                    gate.require("Delete ${rule.name}") {
                                        scope.launch {
                                            withContext(ScreenWork.dispatcher) { dao.deleteCustomRuleWithMembers(rule.ruleId) }
                                            statusMessage = "Deleted ${rule.name}."
                                            refreshState()
                                        }
                                    }
                                }) { Text("Delete") }
                            }
                        }
                    }
                }
            }

            // TAB 3: GUARD
            3 -> {
                if (deviceRole == DeviceRole.STANDALONE) item {
                    GroupedSection(title = "Parent PIN") {
                        StatusPill(
                            text = if (pinConfigured) "PIN is set" else "No PIN yet",
                            tone = if (pinConfigured) StatusTone.GOOD else StatusTone.WARNING
                        )
                        if (!pinConfigured) Text("Without a PIN anyone can change the limits.", style = MaterialTheme.typography.bodySmall)
                        if (pinConfigured && !editsPin) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { editsPin = !editsPin }) { Text("Change PIN") }
                                OutlinedButton(onClick = {
                                    gate.require("Create new recovery codes") {
                                        scope.launch { withContext(ScreenWork.dispatcher) { OwnerSetupSecrets.createRecoveryCodes(dao) } }
                                    }
                                }) { Text("New Recovery Codes") }
                            }
                            Text(
                                "Recovery codes open OmniGuard if you forget the PIN. New ones replace the old ones.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            NewPinFields(newPin, "New PIN, 4 to 8 digits")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    gate.require(if (pinConfigured) "Change the PIN" else "Set a PIN") {
                                        scope.launch {
                                            newPin.problem?.let {
                                                statusMessage = it
                                                return@launch
                                            }
                                            val isFirst = !pinConfigured
                                            ParentCommandEngine.setLocalParentPin(context, newPin.pin)
                                            pinConfigured = true
                                            editsPin = false
                                            newPin.clear()
                                            // Whoever set the PIN is the owner, so show them the codes without asking again.
                                            OwnerSession.open(unlock = OwnerSession.unlock)
                                            withContext(ScreenWork.dispatcher) {
                                                OwnerSetupSecrets.ensureRecoveryCodes(dao)
                                                if (isFirst) {
                                                    GameLockoutCoordinator.activateSharedDeviceDefaults(
                                                        context, includeSpotify = true, includeYoutube = true
                                                    )
                                                }
                                            }
                                            statusMessage = if (isFirst) "The PIN is set. Games, YouTube and Spotify are limited, and Night Quiet is on." else "The PIN is changed."
                                            refreshState()
                                        }
                                    }
                                }) { Text("Save PIN") }
                                if (pinConfigured) {
                                    TextButton(onClick = { editsPin = !editsPin; newPin.clear() }) { Text("Cancel") }
                                    TextButton(onClick = {
                                        gate.require("Remove the PIN, so that anyone can change the limits") {
                                            ParentCommandEngine.clearLocalParentPin(context)
                                            pinConfigured = false
                                            editsPin = false
                                            newPin.clear()
                                            statusMessage = "The PIN is removed."
                                            scope.launch {
                                                // Without any code left, nobody could get past the protection.
                                                withContext(ScreenWork.dispatcher) { SelfProtection.reconcile(context, dao) }
                                                refreshState()
                                            }
                                        }
                                    }) { Text("Remove PIN", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                        SwitchRow(
                            checked = childSharesFingerprint,
                            onCheckedChange = { on ->
                                gate.require("Change fingerprint unlock") {
                                    childSharesFingerprint = on
                                    ParentModeManager.setChildSharesFingerprint(context, on)
                                }
                            }
                        ) { SwitchLabel("My child's finger is saved on this phone", "Then a fingerprint never opens limits, only the PIN or a code") }
                    }
                }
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
                item { BackupCard(gate, backup) }
                item {
                    AppUpdateCard(gate = gate, refreshKey = listOf(resumeTick, access), onMessage = { statusMessage = it })
                }
                item {
                    GroupedSection(title = "Authenticator / TOTP (Second Phone)") {
                        Text(
                            "An authenticator app on your own phone shows a new 6-digit code every 30 seconds. It works here like the PIN.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (totpConfig?.enabled == true) StatusPill(text = "On", tone = StatusTone.GOOD)
                        else if (pendingTotpSecret != null) StatusPill(
                            text = "Not finished — tap Continue Setup & Confirm with a 6-digit code",
                            tone = StatusTone.WARNING
                        )
                        val pendingSecret = pendingTotpSecret
                        if (pendingSecret == null) OutlinedButton(onClick = {
                            gate.require("Set up codes from a second phone") {
                                scope.launch {
                                    OwnerSetupSecrets.beginTotpSetup()
                                    totpConfirmInput = ""
                                }
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (totpConfig?.enabled == true) "Set Up Again" else "Set Up") }

                        if (totpConfig?.enabled == true) {
                            SwitchRow(checked = partnerMode, onCheckedChange = { on ->
                                gate.require("Change screenshot protection") {
                                    scope.launch {
                                        withContext(ScreenWork.dispatcher) { OwnerSetupSecrets.setPartnerMode(dao, on) }
                                        refreshState()
                                    }
                                }
                            }) { SwitchLabel("Somebody else holds the codes", "Blocks screenshots of this app") }
                        }
                        if (pendingSecret != null && !secretsVisible) {
                            OutlinedButton(onClick = { gate.require("Continue the setup of the codes") {} }) { Text("Continue Setup") }
                        }
                        if (pendingSecret != null && secretsVisible) {
                            val otpUri = TotpEngine.buildOtpAuthUri("Parent", secretBase32 = pendingSecret)
                            Text(
                                "1. Scan this with the authenticator app on your own phone, or type the key below into it.",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            QrCodeCard(payload = otpUri, label = "For the authenticator app on your own phone", sizeDp = 170.dp)
                            Text(pendingSecret, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("OmniGuard authenticator link", otpUri))
                                    statusMessage = "Copied. Paste it into the authenticator app."
                                }) { Text("Copy Link") }
                                OutlinedButton(onClick = {
                                    OwnerSession.keepThroughPicker()
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(otpUri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                        .onFailure {
                                            OwnerSession.onPickerResult()
                                            statusMessage = "No authenticator app found on this phone."
                                        }
                                }) { Text("Open App") }
                            }
                            Text("2. Type the 6-digit code that it shows.", style = MaterialTheme.typography.bodyMedium)
                            OutlinedTextField(
                                value = totpConfirmInput,
                                onValueChange = { totpConfirmInput = it.filter(Char::isDigit).take(6) },
                                label = { Text("6-digit code") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = totpConfirmInput.length == 6 && !confirmingTotp,
                                    onClick = {
                                        val code = totpConfirmInput
                                        confirmingTotp = true
                                        scope.launch {
                                            val result = withContext(ScreenWork.dispatcher) {
                                                if (!OwnerAuth.isAuthorized(context, dao)) null
                                                else OwnerSetupSecrets.confirmTotpSetup(dao, code, TrustedTimeClock.now().trustedUtcMs)
                                            }
                                            totpConfirmInput = ""
                                            confirmingTotp = false
                                            if (result == TotpSetupResult.DONE) OwnerSession.open(unlock = OwnerSession.unlock)
                                            statusMessage = when (result) {
                                                TotpSetupResult.DONE -> "Codes from your second phone work now."
                                                TotpSetupResult.NO_SAFE_STORAGE ->
                                                    "This phone cannot store the key safely, so nothing was changed. Use the PIN instead."
                                                TotpSetupResult.WRONG_CODE ->
                                                    "That code does not match. Type the one shown right now. If it still fails, check the time on both phones."
                                                null -> "Unlock OmniGuard again first."
                                            }
                                            refreshState()
                                        }
                                    }
                                ) { Text("Confirm") }
                                TextButton(onClick = { OwnerSetupSecrets.cancelTotpSetup() }) { Text("Cancel") }
                            }
                        }
                    }
                }

                item {
                    MoreSection("Technical Diagnostics", "Tests, a list of events and help with a computer", showTechDiagnostics) {
                        showTechDiagnostics = !showTechDiagnostics
                    }
                }
                if (showTechDiagnostics) {
                    item { LockSelfTestCard() }
                    item {
                        GroupedSection(title = "Troubleshooting") {
                            if (!isChildLocked) {
                                SwitchRow(checked = drillMode, onCheckedChange = { on ->
                                    gate.require(if (on) "Turn on practice mode" else "Turn off practice mode") {
                                        drillMode = on
                                        GameLockoutCoordinator.drillModeEnabled = on
                                    }
                                }) { SwitchLabel("Practice mode", "Time is counted, but nothing is closed") }
                                TitleAndNote("An app stays closed although it should be open?", null)
                                OutlinedButton(onClick = {
                                    gate.require("Open all closed apps") {
                                        scope.launch {
                                            val count = withContext(ScreenWork.dispatcher) {
                                                GrantsLedger.endLockNow(context, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
                                                GameLockoutCoordinator.releaseAllLocks(context)
                                            }
                                            statusMessage = if (count == 0) "No app was closed by OmniGuard." else "Opened $count apps again."
                                            refreshState()
                                        }
                                    }
                                }, modifier = Modifier.fillMaxWidth()) { Text("Open All Closed Apps") }
                                OutlinedButton(onClick = {
                                    gate.require("Export the list of events") {
                                        scope.launch {
                                            val csv = PartnerDigestExporter.exportPrivacyMinimalCsv(rules, ruleUsage.values.mapNotNull { it.today }, events)
                                            val outFile = withContext(ScreenWork.dispatcher) {
                                                ShareLinkUtils.shareCsv(
                                                    context, "OmniGuard events", "omnimonitor_digest_${System.currentTimeMillis()}.csv", csv
                                                )
                                            }
                                            statusMessage = "Saved as ${outFile.name}."
                                        }
                                    }
                                }, modifier = Modifier.fillMaxWidth()) { Text("Export Events (CSV)") }
                            }
                            if (healthStatus?.protectionDegraded == true) {
                                val reasons = healthStatus?.degradedReasons.orEmpty().map { code ->
                                    when (code) {
                                        "ADB_DEBUGGING_ENABLED" -> "USB debugging is on (a computer can remove OmniGuard)"
                                        "DEVICE_ADMIN_INACTIVE" -> "Device admin is off"
                                        "NOTIFICATIONS_DISABLED" -> "Notifications are off"
                                        "BACKGROUND_RESTRICTED" -> "Background battery is restricted"
                                        "UNINSTALL_NOT_BLOCKED" -> "Uninstall block is off"
                                        else -> code
                                    }
                                }.joinToString(" • ")
                                Text(
                                    if (reasons.isNotBlank()) "Protection is not complete: $reasons"
                                    else "Protection is not complete. \"Needs Attention\" on the Overview shows what is missing.",
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Text("How apps are closed: ${PrivilegedShellExecutor.modeLabel()}", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { showAdbSheet = !showAdbSheet }) {
                                Text(if (showAdbSheet) "Hide Computer Commands" else "Rescue With a Computer (ADB)")
                            }
                            if (showAdbSheet) {
                                Text("adb shell pm unsuspend --user 0 <package>", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Text("adb shell cmd appops set --uid <uid> PICTURE_IN_PICTURE allow", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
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
                                Text("This hides full telemetry tabs and activates Focus Guard limits. You need a code from the parent's phone, the PIN or a recovery code to switch back.")
                            },
                            confirmButton = {
                                Button(onClick = {
                                    gate.require("Switch to Personal mode") {
                                        confirmChildSwitch = false
                                        scope.launch {
                                            deviceRole = DeviceRole.CHILD_MANAGED
                                            ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
                                            withContext(ScreenWork.dispatcher) {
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
                                                                statusMessage = "Set a PIN or pair the parent's phone first. Otherwise nobody could switch back."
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
                                pendingRequests.forEach { request ->
                                    val tag = ChildPhone.of(request.pairId).tag
                                    fun answer(minutes: Int, done: String) {
                                        val sent = minutes == 0 || sendCommand(
                                            ParentCommandType.GRANT_PASS, minutes, done, tag = FamilyCommands.targetFor(context, tag)
                                        )
                                        if (minutes == 0) statusMessage = done
                                        if (sent) {
                                            ParentCommandEngine.clearPendingChildRequest(context, tag)
                                            pendingRequests = ParentCommandEngine.getPendingChildRequests(context)
                                        }
                                    }
                                    val who = if (familyChildren.size > 1) ChildPhone.labelOf(tag) else "Time request"
                                    StatusPill(text = "$who: +${request.requestedMinutes}m — ${request.reason}", tone = StatusTone.INFO)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            gate.require("Approve the time request") {
                                                answer(request.requestedMinutes, "Approved +${request.requestedMinutes}m (queued for sync, QR ready).")
                                            }
                                        }) { Text("Approve +${request.requestedMinutes}m") }
                                        OutlinedButton(onClick = {
                                            gate.require("Offer 5 minutes") { answer(5, "Counter-offered +5m wrap-up pass (queued for sync, QR ready).") }
                                        }) { Text("Counter +5m") }
                                        OutlinedButton(onClick = {
                                            gate.require("Answer the time request later") { answer(0, "Deferred request — talk later.") }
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
                                ChildPicker(familyChildren, commandTarget) { commandTarget = it }
                                Text("Grant Extra Time (1 tap, sync + QR):", fontWeight = FontWeight.Medium)
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf(5, 15, 30, 60).forEach { mins ->
                                        OutlinedButton(
                                            onClick = {
                                                gate.require("Grant extra time") {
                                                    sendCommand(
                                                        ParentCommandType.GRANT_PASS, mins, "+${mins}m pass queued. Delivery status is shown below."
                                                    )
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
                                                        sendCommand(ParentCommandType.SET_BUDGET, capMins, "Set ${capMins}m/day cap (queued, QR below).")
                                                    }
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("${capMins}m", maxLines = 1) }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            gate.require("Lock the paired phone") {
                                                sendCommand(ParentCommandType.LOCK_NOW, 0, "Lock queued. Delivery status is shown below.")
                                            }
                                        }) { Text("Lock Now") }
                                        OutlinedButton(onClick = {
                                            gate.require("Unlock the paired phone") {
                                                sendCommand(ParentCommandType.UNLOCK_ALL, 0, "Unlock queued. Delivery status is shown below.")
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
                            ChildPicker(familyChildren, commandTarget) { commandTarget = it }
                            val dispatchGuest: (Int) -> Unit = { mins ->
                                sendCommand(
                                    ParentCommandType.START_GUEST_VISIT, mins, "Guest Visit (${mins}m) QR & sync queued.", ttlMs = 60 * 60_000L
                                )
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
                                    "6-digit code: ${pairingOffer!!.pin6Digit}",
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
                                        statusMessage = withContext(ScreenWork.dispatcher) {
                                            GameLockoutCoordinator.applySignedParentCommand(context, commandTokenInput)
                                        }
                                        commandTokenInput = ""
                                        refreshState()
                                    }
                                }) { Text("Apply Signed Token") }

                                val isOwner = DeviceOwnerEnforcer.isDeviceOwner(context)
                                Text("Device Owner: ${if (isOwner) "ACTIVE" else "Not provisioned"}", fontWeight = FontWeight.Medium)
                                if (isOwner) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            gate.require("Turn on Device Owner protection") {
                                                scope.launch {
                                                    statusMessage = withContext(ScreenWork.dispatcher) { switchProtection(context, dao, on = true) }
                                                    refreshState()
                                                }
                                            }
                                        }) { Text("Enable Guard") }
                                        OutlinedButton(onClick = {
                                            gate.require("Release Device Owner protection") {
                                                scope.launch {
                                                    statusMessage = withContext(ScreenWork.dispatcher) { switchProtection(context, dao, on = false) }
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
                                                "Set a PIN or pair a phone first, so that this can be undone."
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
                                if (safeModeActive) {
                                    Text(
                                        "OmniGuard crashed several times in a row. All limits stay on. Install the newest version if this message comes back.",
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
        if (selectedTab == 0) {
            QuickActionsBar(
                today = today,
                offersParentMode = offersParentMode,
                onAdd = { reviewedMinutes = it },
                onChooseTime = { choosesTime = true },
                onPause = { pause ->
                    gate.require(if (pause) "Pause games for today" else "Open games again") { scope.launch { setPausedToday(pause) } }
                },
                onParentMode = { start ->
                    // Ending only closes something, so it needs no PIN.
                    if (start) gate.require("Pause all limits for you") { scope.launch { switchParentMode(true) } }
                    else scope.launch { switchParentMode(false) }
                },
                onLimitsOn = {
                    gate.require("Turn limits on") { scope.launch { applyQuickPreset(budgetMin.toInt(), true, weekendOnly) } }
                }
            )
        }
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

private const val YOUTUBE = "com.google.android.youtube"
private const val SPOTIFY = "com.spotify.music"
private val MEDIA_PACKAGES = setOf(YOUTUBE, SPOTIFY)

/** Start and end of Night Quiet, in minutes of the day. */
private val SLEEP_TIMES = listOf(21 * 60 to 6 * 60 + 30, 22 * 60 to 6 * 60 + 30, 23 * 60 to 7 * 60)

/** Opens [SeparateLimitDialog] for [rule], or for a new limit. */
private class SeparateLimitEdit(val rule: LockRuleEntity?)

internal data class OtherApp(val packageName: String, val label: String)

/** Every app with an icon that may be limited, also those that are no game. */
internal fun findOtherApps(context: Context): List<OtherApp> {
    val pm = context.packageManager
    val protected = ProtectedPackageGuard.collectDynamicProtectedPackages(context)
    val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return runCatching { pm.queryIntentActivities(launchable, 0) }.getOrDefault(emptyList())
        .distinctBy { it.activityInfo.packageName }
        .filter {
            val pkg = it.activityInfo.packageName
            pkg !in GameClassifier.NEVER_AUTO_LOCK_PACKAGES && !ProtectedPackageGuard.isUntouchedEssential(pkg) &&
                !ProtectedPackageGuard.isProtectedStatic(pkg, protected, context.packageName).isProtected
        }
        .map { OtherApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .sortedBy { it.label.lowercase() }
}

@Composable
private fun AppLimitRow(label: String, packageName: String, checked: Boolean, note: String?, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var icon by remember(packageName) { mutableStateOf(AppIconCache.getCached("$packageName:mono=false")) }
    LaunchedEffect(packageName) { icon = AppIconCache.loadIcon(context, packageName) }
    SwitchRow(checked = checked, onCheckedChange = onChange) {
        Row(
            Modifier.weight(1f).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AppBadge(label, icon?.asImageBitmap())
            Column(Modifier.weight(1f)) { TitleAndNote(label, note) }
        }
    }
}

@Composable
private fun TimeSlider(
    title: String, value: String, position: Float, range: ClosedFloatingPointRange<Float>, stepMinutes: Int, onChange: (Float) -> Unit
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
    Slider(
        value = position.coerceIn(range),
        onValueChange = { onChange((it / stepMinutes).roundToInt() * stepMinutes.toFloat()) },
        valueRange = range,
        modifier = Modifier.semantics {
            contentDescription = title
            stateDescription = value
        }
    )
}
