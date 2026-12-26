package com.omnimonitor.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Today
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CellTower
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.omnimonitor.app.core.MonitorCategory
import com.omnimonitor.app.core.OmniViewModel
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.feature.dataplan.DataPlanScreen
import com.omnimonitor.app.feature.dossier.AppDossierScreen
import com.omnimonitor.app.feature.forensics.ForensicsScreen
import com.omnimonitor.app.feature.hotspot.HotspotScreen
import com.omnimonitor.app.feature.lockout.LockoutRoute
import com.omnimonitor.app.feature.search.CommandPaletteDialog
import com.omnimonitor.app.feature.settings.SettingsScreen
import com.omnimonitor.app.feature.timeline.TimelineScreen
import com.omnimonitor.app.ui.screens.BatteryScreen
import com.omnimonitor.app.ui.screens.BluetoothRfScreen
import com.omnimonitor.app.ui.screens.CpuRamScreen
import com.omnimonitor.app.ui.screens.DeviceTabScreen
import com.omnimonitor.app.ui.screens.FirewallScreen
import com.omnimonitor.app.ui.screens.GnssScreen
import com.omnimonitor.app.ui.screens.HardwareInfoScreen
import com.omnimonitor.app.ui.screens.NetworkDataScreen
import com.omnimonitor.app.ui.screens.NetworkTabScreen
import com.omnimonitor.app.ui.screens.NotificationsScreen
import com.omnimonitor.app.ui.screens.PrivacyScreen
import com.omnimonitor.app.ui.screens.RadioScreen
import com.omnimonitor.app.ui.screens.ScreenTimeScreen
import com.omnimonitor.app.ui.screens.SensorsScreen
import com.omnimonitor.app.ui.screens.SetupWizardScreen
import com.omnimonitor.app.ui.screens.SetupWizardStep
import com.omnimonitor.app.ui.screens.StorageScreen
import com.omnimonitor.app.ui.screens.SystemLogsScreen
import com.omnimonitor.app.ui.screens.TodayTabScreen
import com.omnimonitor.app.ui.screens.ToolsTabScreen
import com.omnimonitor.app.ui.theme.OmniMonitorTheme

private sealed class TopTab(
    val route: String,
    val label: String,
    val outlinedIcon: ImageVector,
    val filledIcon: ImageVector
) {
    data object Today : TopTab("tab_today", "Today", Icons.Outlined.Today, Icons.Filled.Today)
    data object Network : TopTab("tab_network", "Network", Icons.Outlined.CellTower, Icons.Filled.CellTower)
    data object Device : TopTab("tab_device", "Device", Icons.Outlined.Devices, Icons.Filled.Devices)
    data object Tools : TopTab("tab_tools", "Tools", Icons.Outlined.Build, Icons.Filled.Build)
    data object Focus : TopTab("lockout", "Focus", Icons.Outlined.Lock, Icons.Filled.Lock)
    data object Activity : TopTab("timeline", "Activity", Icons.Outlined.History, Icons.Filled.History)
    data object AllTools : TopTab("tab_tools", "All Tools", Icons.Outlined.Build, Icons.Filled.Build)
}

class MainActivity : ComponentActivity() {
    private var pendingRoute by mutableStateOf<String?>(null)
    private var pendingSyncToken by mutableStateOf<String?>(null)
    private var appUnlockedState by mutableStateOf(true)
    private var parentSessionUnlockedState by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.omnimonitor.app.core.security.AppLockGuard.init(applicationContext)
        com.omnimonitor.app.core.security.AppLockGuard.applyFlagSecure(this, com.omnimonitor.app.core.security.AppLockGuard.flagSecureEnabled)
        appUnlockedState = !com.omnimonitor.app.core.security.AppLockGuard.appLockEnabled ||
            !com.omnimonitor.app.core.security.AppLockGuard.isDeviceSecure(this)
        com.omnimonitor.app.core.shortcuts.OmniShortcuts.publish(applicationContext)
        com.omnimonitor.app.core.notifications.OmniNotificationRouter.ensureChannels(applicationContext)
        if (com.omnimonitor.app.feature.lockout.ChildModePolicy.isChildRestricted(
                com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(applicationContext),
                com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer.isDeviceOwner(applicationContext)
            )
        ) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.activateChildProtectionDefaults(applicationContext)
                }
            }
        } else if (com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(applicationContext) ==
            com.omnimonitor.app.feature.lockout.DeviceRole.ADULT_PARENT &&
            com.omnimonitor.app.feature.lockout.ParentCommandEngine.getPairedSecretBase32(applicationContext) != null
        ) {
            com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.startEnforcementService(applicationContext)
        }
        pendingRoute = intent?.getStringExtra("navigate_to")
        pendingSyncToken = com.omnimonitor.app.feature.lockout.ShareLinkUtils.extractTokenFromUri(intent?.data)
        setContent {
            val vm: OmniViewModel = viewModel()
            val rootState by vm.uiState.collectAsStateWithLifecycle()
            val appUnlocked = appUnlockedState
            var lockError by remember { mutableStateOf<String?>(null) }
            var syncBanner by remember { mutableStateOf<String?>(null) }

            androidx.compose.runtime.LaunchedEffect(pendingSyncToken, appUnlocked) {
                if (!appUnlocked) return@LaunchedEffect
                val tok = pendingSyncToken ?: return@LaunchedEffect
                val trimmedTok = tok.trim()
                val isAllowedDeepLinkToken = trimmedTok.startsWith("OMNI1|") ||
                    trimmedTok.startsWith("OMNI_REQ1|") ||
                    trimmedTok.startsWith("OMNI_STAT1|") ||
                    trimmedTok.startsWith("OMNI_APPS1|")
                if (!isAllowedDeepLinkToken) {
                    syncBanner = "Pairing & TOTP QR codes must be scanned in-app."
                    pendingSyncToken = null
                    return@LaunchedEffect
                }
                val dao = com.omnimonitor.app.core.database.AppDatabase.getInstance(applicationContext).lockDao()
                val nowUtc = com.omnimonitor.app.feature.lockout.TrustedTimeClock.now().trustedUtcMs
                val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler.handleScannedPayload(
                        applicationContext, dao, tok, nowUtc
                    )
                }
                syncBanner = when (outcome) {
                    is com.omnimonitor.app.feature.lockout.QrFamilyOutcome.Paired -> outcome.message
                    is com.omnimonitor.app.feature.lockout.QrFamilyOutcome.CommandApplied -> outcome.message
                    is com.omnimonitor.app.feature.lockout.QrFamilyOutcome.ChildRequestReceived ->
                        "Time request: +${outcome.request.requestedMinutes}m (${outcome.request.reason})"
                    is com.omnimonitor.app.feature.lockout.QrFamilyOutcome.Rejected -> outcome.reason
                }
                pendingSyncToken = null
            }

            if (syncBanner != null) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { syncBanner = null },
                    title = { Text("Family Sync") },
                    text = { Text(syncBanner!!) },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = { syncBanner = null }) { Text("OK") }
                    }
                )
            }

            androidx.compose.runtime.LaunchedEffect(appUnlocked) {
                if (!appUnlocked) {
                    com.omnimonitor.app.core.security.AppLockGuard.promptUnlock(
                        activity = this@MainActivity,
                        onUnlocked = { appUnlockedState = true },
                        onError = { msg -> lockError = msg }
                    )
                }
            }

            OmniMonitorTheme(
                themeMode = rootState.dataPlanSettings.themeMode,
                useDynamicColor = rootState.dataPlanSettings.useDynamicColor
            ) {
                if (!appUnlocked) {
                    androidx.compose.material3.Surface(modifier = Modifier.fillMaxSize()) {
                        androidx.compose.foundation.layout.Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                                .padding(24.dp),
                            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
                        ) {
                            Text("OmniMonitor Locked", style = MaterialTheme.typography.headlineSmall)
                            if (lockError != null) {
                                Text(lockError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            androidx.compose.foundation.layout.Spacer(Modifier.height(14.dp))
                            androidx.compose.material3.Button(onClick = {
                                lockError = null
                                com.omnimonitor.app.core.security.AppLockGuard.promptUnlock(
                                    activity = this@MainActivity,
                                    onUnlocked = { appUnlockedState = true },
                                    onError = { msg -> lockError = msg }
                                )
                            }) { Text("Unlock") }
                        }
                    }
                } else {
                    OmniMonitorApp(
                        viewModel = vm,
                        initialRoute = pendingRoute,
                        onConsumeInitialRoute = { pendingRoute = null },
                        parentSessionUnlocked = parentSessionUnlockedState,
                        onParentSessionUnlockedChange = { parentSessionUnlockedState = it }
                    )
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            if (com.omnimonitor.app.core.security.AppLockGuard.appLockEnabled &&
                com.omnimonitor.app.core.security.AppLockGuard.isDeviceSecure(this)
            ) {
                appUnlockedState = false
            }
            parentSessionUnlockedState = false
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRoute = intent.getStringExtra("navigate_to")
        com.omnimonitor.app.feature.lockout.ShareLinkUtils.extractTokenFromUri(intent.data)?.let {
            pendingSyncToken = it
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OmniMonitorApp(
    viewModel: OmniViewModel = viewModel(),
    initialRoute: String? = null,
    onConsumeInitialRoute: () -> Unit = {},
    parentSessionUnlocked: Boolean = false,
    onParentSessionUnlockedChange: (Boolean) -> Unit = {}
) {
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val backStack by navController.currentBackStackEntryAsState()
    val currentDestination = backStack?.destination
    val isFocusFirstNow = uiState.dataPlanSettings.appExperienceMode ==
        com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST
    androidx.compose.runtime.LaunchedEffect(initialRoute, currentDestination) {
        if (currentDestination == null) return@LaunchedEffect
        val route = initialRoute ?: return@LaunchedEffect
        when (route) {
            "dashboard" -> {
                val target = if (isFocusFirstNow) TopTab.Focus.route else TopTab.Today.route
                navController.navigate(target) { launchSingleTop = true }
            }
            "mark_moment" -> {
                viewModel.addTimelineNote("Marked Moment (Shortcut)")
                navController.navigate("timeline") { launchSingleTop = true }
            }
            else -> {
                val mapped = when (route) {
                    "diagnostics" -> "tools_hub"
                    "wizard" -> "setup"
                    "cpuram" -> MonitorCategory.CPU_RAM.route
                    "screentime" -> MonitorCategory.SCREEN_TIME.route
                    "logs" -> MonitorCategory.SYSTEM_LOGS.route
                    "hardware" -> MonitorCategory.HARDWARE_INFO.route
                    "bluetooth" -> MonitorCategory.BLUETOOTH_RF.route
                    "gnss" -> MonitorCategory.GNSS_LOCATION.route
                    "network" -> MonitorCategory.NETWORK_DATA.route
                    else -> route
                }
                if (navController.graph.findNode(mapped) != null) {
                    navController.navigate(mapped) { launchSingleTop = true }
                }
            }
        }
        onConsumeInitialRoute()
    }
    val currentRoute = currentDestination?.route ?: TopTab.Today.route

    val context = androidx.compose.ui.platform.LocalContext.current
    var initialChildRestricted by remember {
        mutableStateOf(
            com.omnimonitor.app.feature.lockout.ChildModePolicy.isChildRestricted(
                com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(context),
                com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer.isDeviceOwner(context)
            )
        )
    }
    androidx.compose.runtime.DisposableEffect(context) {
        val prefs = context.getSharedPreferences("omnimonitor_parent_child", android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "role") {
                initialChildRestricted = com.omnimonitor.app.feature.lockout.ChildModePolicy.isChildRestricted(
                    com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(context),
                    com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer.isDeviceOwner(context)
                )
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    if (initialChildRestricted && !parentSessionUnlocked) {
        com.omnimonitor.app.feature.lockout.ChildMySpaceScreen(
            settings = uiState.dataPlanSettings,
            onSelectThemeMode = viewModel::setThemeMode,
            onToggleDynamicColor = viewModel::setUseDynamicColor,
            onParentUnlocked = { onParentSessionUnlockedChange(true) }
        )
        return
    }

    if (!uiState.dataPlanSettings.onboardingCompleted) {
        WelcomeIntentGate(
            onChooseFocusShared = {
                viewModel.setAppExperienceMode(com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST)
                viewModel.setOnboardingCompleted(true)
            },
            onChooseFullMonitor = {
                viewModel.setAppExperienceMode(com.omnimonitor.app.core.datastore.AppExperienceMode.FULL_MONITOR)
                viewModel.setOnboardingCompleted(true)
            },
            onSkip = { viewModel.setOnboardingCompleted(true) }
        )
        return
    }

    val isFocusFirst = uiState.dataPlanSettings.appExperienceMode ==
        com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST
    val initialStartRoute = remember {
        if (com.omnimonitor.app.core.datastore.DataPlanPreferences.getAppExperienceModeSync(context) ==
            com.omnimonitor.app.core.datastore.AppExperienceMode.FOCUS_FIRST
        ) {
            TopTab.Focus.route
        } else {
            TopTab.Today.route
        }
    }
    var previousFocusFirst by remember { mutableStateOf(isFocusFirst) }
    androidx.compose.runtime.LaunchedEffect(isFocusFirst) {
        if (previousFocusFirst != isFocusFirst) {
            previousFocusFirst = isFocusFirst
            val targetRoot = if (isFocusFirst) TopTab.Focus.route else TopTab.Today.route
            navController.navigate(targetRoot) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }
    val topTabs = if (isFocusFirst) {
        listOf(TopTab.Focus, TopTab.Activity, TopTab.AllTools)
    } else {
        listOf(TopTab.Today, TopTab.Network, TopTab.Device, TopTab.Tools)
    }
    val isTopTab = topTabs.any { it.route == currentRoute }
    val activeCategory = MonitorCategory.entries.firstOrNull { it.route == currentRoute }
    val missingAccessCount = uiState.apiDiagnostics.count { it.state == CapabilityState.NEEDS_ACCESS }
    var showPalette by remember { mutableStateOf(false) }

    if (showPalette) {
        val context = androidx.compose.ui.platform.LocalContext.current
        CommandPaletteDialog(
            events = uiState.timelineSummary.events,
            apps = uiState.privacyReports.map { it.appName to it.packageName },
            pinnedRoutes = uiState.dataPlanSettings.pinnedRoutes,
            onDismiss = { showPalette = false },
            onNavigate = { route -> navController.navigate(route) },
            onExecuteAction = { result ->
                when (result.actionType) {
                    com.omnimonitor.app.feature.search.PaletteActionType.MARK_MOMENT -> {
                        viewModel.addTimelineNote("Marked Moment")
                        navController.navigate("timeline")
                    }
                    com.omnimonitor.app.feature.search.PaletteActionType.TOGGLE_HUD -> {
                        if (android.provider.Settings.canDrawOverlays(context)) {
                            val svc = android.content.Intent(context, com.omnimonitor.app.core.monitoring.FloatingHudService::class.java)
                            context.startForegroundService(svc)
                        } else {
                            navController.navigate("tools_hub")
                        }
                    }
                    com.omnimonitor.app.feature.search.PaletteActionType.RUN_HEALTH_PROBE -> {
                        viewModel.runInternetHealthCheck()
                        navController.navigate("radio")
                    }
                    com.omnimonitor.app.feature.search.PaletteActionType.OPEN_DOSSIER,
                    com.omnimonitor.app.feature.search.PaletteActionType.NAVIGATE -> {
                        navController.navigate(result.targetRoute)
                    }
                }
            },
            onTogglePin = viewModel::togglePinnedRoute
        )
    }

    val screenTitle = when (currentRoute) {
        TopTab.Today.route -> "OmniMonitor • Today"
        TopTab.Network.route -> "Network & Data"
        TopTab.Device.route -> "Device & Health"
        TopTab.Tools.route -> if (isFocusFirst) "All Tools" else "Tools & Lab"
        TopTab.Focus.route -> "Focus & Shared Mode"
        "timeline" -> if (isFocusFirst) "Activity" else "Between X & Y"
        "hotspot" -> "Hotspot & Tethering"
        "dataplan" -> "Data Plans"
        "forensics" -> "Privacy & Forensics"
        "devices" -> "Devices & Fleet"
        "settings" -> "Settings & Diagnostics"
        else -> activeCategory?.title ?: "OmniMonitor"
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = if (isTopTab) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier,
        topBar = {
            if (isTopTab) {
                LargeTopAppBar(
                    title = { Text(screenTitle) },
                    scrollBehavior = scrollBehavior,
                    colors = TopAppBarDefaults.largeTopAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        scrolledContainerColor = MaterialTheme.colorScheme.surface
                    ),
                    actions = {
                        IconButton(onClick = { showPalette = true }) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = "Command Palette"
                            )
                        }
                        IconButton(onClick = { viewModel.refreshHeavyCollectors() }) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Refresh"
                            )
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = { Text(screenTitle) },
                    navigationIcon = {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back"
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { showPalette = true }) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = "Command Palette"
                            )
                        }
                        IconButton(onClick = { viewModel.refreshHeavyCollectors() }) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Refresh"
                            )
                        }
                    }
                )
            }
        },
        bottomBar = {
            val useNavRail = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600
            if (isTopTab && !useNavRail) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    topTabs.forEach { tab ->
                        val isSelected = currentDestination?.hierarchy?.any { it.route == tab.route } == true
                        val navIcon = if (isSelected) tab.filledIcon else tab.outlinedIcon
                        NavigationBarItem(
                            icon = {
                                if (tab == TopTab.Tools && missingAccessCount > 0) {
                                    BadgedBox(badge = { Badge { Text("$missingAccessCount") } }) {
                                        Icon(navIcon, contentDescription = tab.label)
                                    }
                                } else {
                                    Icon(navIcon, contentDescription = tab.label)
                                }
                            },
                            label = { Text(tab.label) },
                            selected = isSelected,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        val useNavRail = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600
        androidx.compose.foundation.layout.Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (isTopTab && useNavRail) {
                androidx.compose.material3.NavigationRail(
                    windowInsets = androidx.compose.foundation.layout.WindowInsets(0)
                ) {
                    topTabs.forEach { tab ->
                        val isSelected = currentDestination?.hierarchy?.any { it.route == tab.route } == true
                        val navIcon = if (isSelected) tab.filledIcon else tab.outlinedIcon
                        androidx.compose.material3.NavigationRailItem(
                            selected = isSelected,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                if (tab == TopTab.Tools && missingAccessCount > 0) {
                                    BadgedBox(badge = { Badge { Text("$missingAccessCount") } }) {
                                        Icon(navIcon, contentDescription = tab.label)
                                    }
                                } else {
                                    Icon(navIcon, contentDescription = tab.label)
                                }
                            },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
            NavHost(
                navController = navController,
                startDestination = initialStartRoute,
                modifier = Modifier.weight(1f)
            ) {
            composable(TopTab.Today.route) {
                TodayTabScreen(
                    state = uiState,
                    onSelectCategory = { navController.navigate(it.route) },
                    onOpenRoute = { navController.navigate(it) },
                    onOpenSearch = { showPalette = true }
                )
            }
            composable(TopTab.Network.route) {
                NetworkTabScreen(
                    state = uiState,
                    onSelectCategory = { navController.navigate(it.route) },
                    onOpenRoute = { navController.navigate(it) }
                )
            }
            composable(TopTab.Device.route) {
                DeviceTabScreen(
                    state = uiState,
                    onSelectCategory = { navController.navigate(it.route) }
                )
            }
            composable(TopTab.Tools.route) {
                ToolsTabScreen(
                    state = uiState,
                    onSelectCategory = { navController.navigate(it.route) },
                    onOpenRoute = { navController.navigate(it) }
                )
            }
            composable("timeline") {
                TimelineScreen(
                    summary = uiState.timelineSummary,
                    onSelectHoursWindow = viewModel::selectTimelineWindow,
                    onSelectCustomRange = viewModel::selectCustomTimelineRange,
                    onAddNote = viewModel::addTimelineNote
                )
            }
            composable("hotspot") {
                HotspotScreen(
                    snapshot = uiState.hotspot,
                    sessions = uiState.hotspotSessions
                )
            }
            composable("dataplan") {
                DataPlanScreen(
                    settings = uiState.dataPlanSettings,
                    mobileUsedBytes = uiState.network.mobileBytes24h,
                    wifiUsedBytes = uiState.network.wifiBytes24h,
                    onSavePlan = viewModel::saveDataPlan
                )
            }
            composable("forensics") {
                ForensicsScreen(
                    cameraStatus = uiState.cameraStatus,
                    micStatus = uiState.micStatus,
                    deepSleep = uiState.deepSleep,
                    exitReasons = uiState.exitReasons,
                    elfReport = uiState.elfReport,
                    isolatedAppsCount = uiState.privacyReports.count { it.isolatedServiceCount > 0 }
                )
            }
            composable("settings") {
                com.omnimonitor.app.feature.lockout.ChildSettingsGate {
                    SettingsScreen(
                        diagnostics = uiState.apiDiagnostics,
                        failures = uiState.activeFailures,
                        coverage = uiState.coverageLedger,
                        bootSessions = uiState.bootSessions,
                        settings = uiState.dataPlanSettings,
                        shizuku = uiState.shizukuStatus,
                        webCompanion = uiState.webCompanion,
                        onToggleNotificationTitles = viewModel::setStoreNotificationTitles,
                        onToggleWebCompanion = viewModel::toggleWebCompanion,
                        onSelectThemeMode = viewModel::setThemeMode,
                        onToggleDynamicColor = viewModel::setUseDynamicColor,
                        onSelectAppExperienceMode = viewModel::setAppExperienceMode
                    )
                }
            }
            composable("lockout") {
                LockoutRoute(
                    usageAccessGranted = uiState.apiDiagnostics.any {
                        it.name.contains("Usage", ignoreCase = true) && it.state == CapabilityState.AVAILABLE
                    },
                    onOpenDevices = { navController.navigate("devices") }
                )
            }
            composable("devices") {
                com.omnimonitor.app.feature.lockout.DevicesScreen()
            }
            composable("tools_hub") {
                com.omnimonitor.app.core.diagnostics.DiagnosticsHubScreen(
                    batteryPercent = uiState.battery.levelPercent
                )
            }
            composable("setup") {
                SetupWizardScreen(
                    steps = uiState.apiDiagnostics.map { cap ->
                        SetupWizardStep(
                            id = cap.name,
                            title = cap.name,
                            description = cap.detail,
                            granted = cap.state == CapabilityState.AVAILABLE,
                            optional = cap.name.contains("Shizuku", ignoreCase = true)
                        )
                    },
                    onGrantStep = { navController.navigate("settings") },
                    appExperienceMode = uiState.dataPlanSettings.appExperienceMode,
                    onSelectAppExperienceMode = viewModel::setAppExperienceMode
                )
            }
            composable(MonitorCategory.NETWORK_DATA.route) { NetworkDataScreen(uiState) }
            composable(MonitorCategory.SCREEN_TIME.route) { ScreenTimeScreen(uiState) }
            composable(MonitorCategory.STORAGE.route) {
                StorageScreen(
                    state = uiState,
                    onScanCleaner = viewModel::scanStorageCleaner
                )
            }
            composable(MonitorCategory.CPU_RAM.route) { CpuRamScreen(uiState) }
            composable(MonitorCategory.BATTERY.route) { BatteryScreen(uiState) }
            composable(MonitorCategory.PRIVACY.route) {
                PrivacyScreen(
                    state = uiState,
                    onOpenDossier = { pkg -> navController.navigate("dossier/$pkg") }
                )
            }
            composable("dossier/{packageName}") { entry ->
                val pkg = entry.arguments?.getString("packageName") ?: ""
                AppDossierScreen(packageName = pkg, state = uiState)
            }
            composable(MonitorCategory.FIREWALL.route) {
                FirewallScreen(
                    state = uiState,
                    onTogglePackage = viewModel::toggleBlockedPackage
                )
            }
            composable(MonitorCategory.NOTIFICATIONS.route) { NotificationsScreen(uiState) }
            composable(MonitorCategory.RADIO.route) {
                RadioScreen(
                    state = uiState,
                    onRunHealthCheck = viewModel::runInternetHealthCheck,
                    onRunRawDns = viewModel::runRawDnsQuery,
                    onInspectTls = viewModel::inspectTlsCertificate
                )
            }
            composable(MonitorCategory.SYSTEM_LOGS.route) {
                SystemLogsScreen(
                    state = uiState,
                    onLoadLogs = viewModel::loadSystemLogs
                )
            }
            composable(MonitorCategory.SENSORS.route) { SensorsScreen(uiState) }
            composable(MonitorCategory.HARDWARE_INFO.route) { HardwareInfoScreen(uiState) }
            composable(MonitorCategory.BLUETOOTH_RF.route) {
                BluetoothRfScreen(
                    state = uiState,
                    onToggleBleScan = viewModel::toggleBleScan
                )
            }
            composable(MonitorCategory.GNSS_LOCATION.route) { GnssScreen(uiState) }
        }
        }
    }
}

@Composable
private fun WelcomeIntentGate(
    onChooseFocusShared: () -> Unit,
    onChooseFullMonitor: () -> Unit,
    onSkip: () -> Unit
) {
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        androidx.compose.foundation.layout.Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                .padding(24.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
        ) {
            Text(
                text = "Welcome to OmniMonitor",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
            )
            androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
            Text(
                text = "Zero-cloud device intelligence, telemetry & workstation. You can switch modes anytime in Settings.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp))
            com.omnimonitor.app.ui.components.GroupedSection(title = "Full Device Monitor (Recommended)") {
                Text(
                    text = "All telemetry tabs upfront: Today, Network, Device, and Tools — including optional Focus Guard.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                androidx.compose.material3.Button(
                    onClick = onChooseFullMonitor,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Use Full Device Monitor")
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
            com.omnimonitor.app.ui.components.GroupedSection(title = "Focus & Shared Phone") {
                Text(
                    text = "Calm 3-tab shell: Focus Guard, Activity, and All Tools. Great for shared phones, YouTube/Spotify quotas, and Night Quiet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                androidx.compose.material3.OutlinedButton(
                    onClick = onChooseFocusShared,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Use Focus & Shared Mode")
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
            androidx.compose.material3.TextButton(
                onClick = onSkip,
                modifier = Modifier.align(androidx.compose.ui.Alignment.End)
            ) {
                Text("Skip")
            }
        }
    }
}
