package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.datastore.OmniThemeMode
import com.omnimonitor.app.core.qr.QrCodeCard
import com.omnimonitor.app.core.qr.QrScannerDialog
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Calm 3-tab "My Space" shell shown ONLY inside OmniMonitor when Child Mode is active.
 * Keeps the phone itself 100% normal; hides all admin/surveillance chrome and jargon.
 * Quietly opens a Parent TOTP door on long-press of the "My Space" title or footer version.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChildMySpaceScreen(
    settings: DataPlanSettings,
    onSelectThemeMode: (OmniThemeMode) -> Unit,
    onToggleDynamicColor: (Boolean) -> Unit,
    onParentUnlocked: () -> Unit,
    openUsage: Boolean = false,
    navigationRequest: Int = 0
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { AppDatabase.getInstance(context).lockDao() }
    val prefs = remember { context.getSharedPreferences("omni_child_space", Context.MODE_PRIVATE) }

    val rules by dao.observeRules().collectAsState(initial = emptyList())
    val mainRule = rules.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }

    var usedMs by remember { mutableLongStateOf(0L) }
    var streakDays by remember { mutableIntStateOf(0) }
    var holidayGraceMin by remember { mutableIntStateOf(0) }
    var borrowAdjMin by remember { mutableIntStateOf(0) }
    var todayCycleKey by remember { mutableStateOf("") }
    var lockNow by remember { mutableStateOf(false) }
    var borrowedToday by remember { mutableStateOf(false) }
    var usageBreakdown by remember { mutableStateOf(UsageBreakdownReport(0L, emptyList(), emptyList(), emptyMap())) }
    var recentUsages by remember { mutableStateOf<List<com.omnimonitor.app.core.database.entity.LockPoolUsageEntity>>(emptyList()) }
    var usageOpen by rememberSaveable(navigationRequest) { mutableStateOf(openUsage) }
    var selectedFilterPkg by remember { mutableStateOf<String?>(null) }
    var showAllSessions by remember { mutableStateOf(false) }
    LaunchedEffect(mainRule) {
        while (true) {
            withContext(Dispatchers.IO) {
                val r = mainRule ?: GameLockoutCoordinator.ensureDefaultGamesPool(context)
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                val cKey = LockPolicyEngine.computeCycleKey(nowUtc, r.zoneId, r.resetHour)
                todayCycleKey = cKey
                val usage = FocusStreakTracker.load(dao, r, nowUtc)
                usedMs = usage.today?.usedMs ?: 0L
                usageBreakdown = UsageSessionAggregator.today(dao, r, nowUtc)
                val allowance = GrantsLedger.allowance(context, r, nowUtc)
                holidayGraceMin = allowance.holidayGraceMinutes
                borrowAdjMin = allowance.adjustmentMinutes
                borrowedToday = allowance.borrowedThisCycle
                lockNow = allowance.lockNow
                recentUsages = usage.recent.take(7)
                streakDays = usage.streak.streakDays
            }
            kotlinx.coroutines.delay(10_000L)
        }
    }

    val baseBudgetMin = (mainRule?.let { WeekendPool.plannedBudgetMs(it, todayCycleKey) } ?: (60 * 60_000L)) / 60_000L
    val budgetMin = (baseBudgetMin + holidayGraceMin + borrowAdjMin).coerceAtLeast(0L)
    val usedMin = usedMs / 60_000L
    val leftMin = if (lockNow) 0L else ((budgetMin * 60_000L - usedMs) / 60_000L).coerceAtLeast(0L)
    val inGraceNow = holidayGraceMin > 0 && usedMin >= baseBudgetMin && leftMin > 0
    val progress = if (budgetMin > 0L) (usedMin.toFloat() / budgetMin.toFloat()).coerceIn(0f, 1f) else 0f

    var selectedTab by remember { mutableIntStateOf(0) }
    var flexPaused by remember { mutableStateOf(prefs.getBoolean("flex_paused", false)) }
    var windDownChoice by remember { mutableIntStateOf(WindDownReminder.minutesBefore(context)) }
    var askReason by remember { mutableStateOf("Finishing match") }
    var askMinutes by remember { mutableIntStateOf(15) }
    var askResult by remember { mutableStateOf<String?>(null) }
    var askQrPayload by remember { mutableStateOf<String?>(null) }
    var showChildScanner by remember { mutableStateOf(false) }
    var p2pStatus by remember { mutableStateOf("Offline QR ready") }
    val p2pMgr = remember { WifiP2pSyncManager(context) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { p2pMgr.stopDiscovery() }
    }

    var showParentDoor by remember { mutableStateOf(false) }
    var parentTotpInput by remember { mutableStateOf("") }
    var parentDoorError by remember { mutableStateOf<String?>(null) }

    if (showChildScanner) {
        QrScannerDialog(
            title = "Scan Primary Phone QR",
            hint = "Scan your Primary Phone's pairing QR or +15m pass QR.",
            onScanned = { raw ->
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        QrPairingAndCommandHandler.handleScannedPayload(
                            context, dao, raw, TrustedTimeClock.now().trustedUtcMs,
                            ownerAuthorized = OwnerAuth.isAuthorized(context, dao)
                        )
                    }
                    askResult = when (outcome) {
                        is QrFamilyOutcome.Paired -> outcome.message
                        is QrFamilyOutcome.CommandApplied -> outcome.message
                        is QrFamilyOutcome.ChildRequestReceived -> "Scanned request."
                        is QrFamilyOutcome.Rejected -> outcome.reason
                    }
                }
            },
            onDismiss = { showChildScanner = false }
        )
    }

    if (showParentDoor) {
        AlertDialog(
            onDismissRequest = {
                showParentDoor = false
                parentTotpInput = ""
                parentDoorError = null
            },
            title = { Text("Primary Phone Access") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Enter the 6-digit Primary Phone TOTP code to open full controls.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = parentTotpInput,
                        onValueChange = { parentTotpInput = it },
                        label = { Text("6-digit TOTP or Recovery Code") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (parentDoorError != null) {
                        Text(parentDoorError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    var canResetFreely by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        canResetFreely = withContext(Dispatchers.IO) { OwnerAuth.needsNoUnlock(context, dao) }
                    }
                    if (canResetFreely && !DeviceOwnerEnforcer.isDeviceOwner(context)) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = {
                                ParentCommandEngine.setRole(context, DeviceRole.STANDALONE)
                                showParentDoor = false
                                onParentUnlocked()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Reset to Just Me (No PIN/TOTP Configured)") }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        val outcome = withContext(Dispatchers.IO) {
                            OwnerAuth.unlock(context, dao, parentTotpInput)
                        }
                        if (outcome.authorized) {
                            showParentDoor = false
                            parentTotpInput = ""
                            parentDoorError = null
                            onParentUnlocked()
                        } else {
                            parentDoorError = outcome.message
                        }
                    }
                }) { Text("Unlock") }
            },
            dismissButton = {
                TextButton(onClick = { showParentDoor = false }) { Text("Cancel") }
            }
        )
    }

    if (usageOpen) {
        UsageTimeScreen(onBack = { usageOpen = false })
        return
    }

    val tabItems = listOf(
        Triple("My Day", Icons.Outlined.WbSunny, Icons.Filled.WbSunny),
        Triple("My Plan", Icons.Outlined.CalendarToday, Icons.Filled.CalendarToday),
        Triple("Ask / Style", Icons.Outlined.AutoAwesome, Icons.Filled.AutoAwesome)
    )

    Scaffold(
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                tabItems.forEachIndexed { idx, (label, outlined, filled) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = { Icon(if (selectedTab == idx) filled else outlined, contentDescription = label) },
                        label = { Text(label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {},
                            onLongClickLabel = "Open Primary Phone access",
                            onLongClick = { showParentDoor = true }
                        )
                ) {
                    Text(
                        text = "My Space",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Your calm daily rhythm and choices",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            when (selectedTab) {
                // TAB 0: MY DAY
                0 -> {
                    item {
                        val notifsOk = remember {
                            androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
                        }
                        val battOk = remember {
                            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
                        }
                        if (!notifsOk || !battOk) {
                            GroupedSection(title = "Keep Reminders Reliable") {
                                Text(
                                    text = if (!notifsOk) {
                                        "Turn on notifications so you get your wind-down cue and approved extra-time updates."
                                    } else {
                                        "Allow unrestricted battery so your daily timer doesn't pause in the background."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(onClick = {
                                    val i = if (!notifsOk) {
                                        android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                            putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        }
                                    } else {
                                        android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                            data = android.net.Uri.parse("package:${context.packageName}")
                                        }
                                    }
                                    runCatching { context.startActivity(i) }
                                }) {
                                    Text(if (!notifsOk) "Allow Notifications" else "Allow Unrestricted Battery")
                                }
                            }
                        }
                    }

                    if (streakDays >= 14) {
                        item {
                            GroupedSection(title = "Two Weeks Within Your Plan") {
                                StatusPill(text = "$streakDays days within your plan", tone = StatusTone.GOOD)
                                Text(
                                    text = "You could ask your parent about more freedom.",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    item {
                        val sem = LocalOmniSemanticColors.current
                        val ringColor = when {
                            progress >= 0.9f -> sem.warning
                            else -> sem.good
                        }
                        val trackColor = MaterialTheme.colorScheme.surfaceVariant
                        GroupedSection {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(84.dp)
                                        .semantics {
                                            contentDescription = "${leftMin} minutes remaining out of ${budgetMin} minutes today"
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Canvas(modifier = Modifier.fillMaxSize()) {
                                        val stroke = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round)
                                        drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
                                        drawArc(color = ringColor, startAngle = -90f, sweepAngle = (1f - progress) * 360f, useCenter = false, style = stroke)
                                    }
                                    Text("${leftMin}m", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    var resting by remember { mutableStateOf<String?>(null) }
                                    LaunchedEffect(leftMin, mainRule) {
                                        // A break or Night Quiet can end while this page is open.
                                        while (true) {
                                            resting = withContext(Dispatchers.IO) {
                                                val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
                                                mainRule?.takeIf { it.enabled }?.let { LockExplanation.load(context, it.ruleId, nowUtc) }
                                                    ?.let { "${it.cause}. ${it.opensAgain(nowUtc)}" }
                                            }
                                            kotlinx.coroutines.delay(15_000L)
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        StatusPill(
                                            text = when {
                                                resting != null -> "Resting"
                                                inGraceNow -> "In Holiday Grace"
                                                else -> "Ready"
                                            },
                                            tone = if (resting != null) StatusTone.WARNING else StatusTone.GOOD
                                        )
                                        if (holidayGraceMin > 0) {
                                            StatusPill(
                                                text = "+${holidayGraceMin}m Holiday Grace",
                                                tone = StatusTone.INFO
                                            )
                                        }
                                    }
                                    Text(
                                        text = "${leftMin}m left today",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    resting?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                                    Text(
                                        text = if (holidayGraceMin > 0) {
                                            "${usedMin}m used • ${baseBudgetMin}m limit + ${holidayGraceMin}m holiday grace"
                                        } else {
                                            "${usedMin}m used of ${baseBudgetMin}m daily plan"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    item {
                        GroupedSection(title = "Where Today's Time Went") {
                                Text(
                                    text = "A clear mirror of your sessions today — tap any app to inspect when it ran.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (recentUsages.isNotEmpty()) {
                                    val chartPrimary = MaterialTheme.colorScheme.primary
                                    val chartSecondary = MaterialTheme.colorScheme.secondary
                                    val ordered7d = recentUsages.sortedBy { it.cycleKey }
                                    val avgMin7d = (ordered7d.sumOf { it.usedMs } / ordered7d.size.coerceAtLeast(1)) / 60_000L
                                    val maxMin7d = ordered7d.maxOf { (it.usedMs / 60_000L) }.coerceAtLeast(budgetMin.coerceAtLeast(1L))
                                    Text(
                                        text = "7-Day Trend: Today ${usedMin}m vs ${avgMin7d}m avg",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth().height(42.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.Bottom
                                    ) {
                                        ordered7d.forEach { day ->
                                            val dayMin = (day.usedMs / 60_000L)
                                            val frac = (dayMin.toFloat() / maxMin7d.toFloat()).coerceIn(0.08f, 1f)
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Bottom
                                            ) {
                                                androidx.compose.foundation.Canvas(
                                                    modifier = Modifier.fillMaxWidth().height((28f * frac).dp)
                                                ) {
                                                    drawRect(
                                                        color = if (day.cycleKey == todayCycleKey) chartPrimary else chartSecondary.copy(alpha = 0.65f)
                                                    )
                                                }
                                                Text(
                                                    text = day.cycleKey.take(10).takeLast(2),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                                TextButton(onClick = { usageOpen = true }) { Text("See when & where, last 7 days") }
                                if (usageBreakdown.appSummaries.size >= 2) {
                                    val totalAppMs = usageBreakdown.appSummaries.sumOf { it.totalMs }.coerceAtLeast(1L)
                                    val sliceColors = listOf(
                                        MaterialTheme.colorScheme.primary,
                                        MaterialTheme.colorScheme.secondary,
                                        MaterialTheme.colorScheme.tertiary,
                                        MaterialTheme.colorScheme.outline
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        androidx.compose.foundation.Canvas(modifier = Modifier.size(56.dp)) {
                                            var startAngle = -90f
                                            usageBreakdown.appSummaries.take(4).forEachIndexed { idx, app ->
                                                val sweep = (app.totalMs.toFloat() / totalAppMs.toFloat()) * 360f
                                                drawArc(
                                                    color = sliceColors[idx % sliceColors.size],
                                                    startAngle = startAngle,
                                                    sweepAngle = sweep,
                                                    useCenter = false,
                                                    style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Butt)
                                                )
                                                startAngle += sweep
                                            }
                                        }
                                        Text(
                                            text = "Top ${usageBreakdown.appSummaries.take(4).size} apps share today",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            if (usageBreakdown.appSummaries.isEmpty()) {
                                Text(
                                    text = "No recorded sessions yet today — sessions appear here automatically as you play or watch.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    usageBreakdown.byTimeOfDayMs.forEach { (bucket, ms) ->
                                        val mins = (ms / 60_000L).coerceAtLeast(1L)
                                        StatusPill(text = "$bucket ${mins}m", tone = StatusTone.INFO)
                                    }
                                }
                                val pm = context.packageManager
                                usageBreakdown.appSummaries.forEach { app ->
                                    val label = remember(app.packageName) {
                                        if (app.packageName.startsWith("webgame:")) {
                                            app.packageName.removePrefix("webgame:")
                                        } else {
                                            runCatching {
                                                pm.getApplicationLabel(pm.getApplicationInfo(app.packageName, 0)).toString()
                                            }.getOrDefault(app.packageName)
                                        }
                                    }
                                    val mins = app.totalMs / 60_000L
                                    val durLabel = if (mins > 0) "${mins}m" else "<1m"
                                    val isSelected = selectedFilterPkg == app.packageName
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .combinedClickable(onClick = {
                                                selectedFilterPkg = if (isSelected) null else app.packageName
                                            })
                                            .padding(vertical = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = if (isSelected) "$label (Filtered)" else label,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                            )
                                            Text(
                                                text = "$durLabel • ${app.sessionCount}x",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        androidx.compose.material3.LinearProgressIndicator(
                                            progress = { app.shareFraction },
                                            modifier = Modifier.fillMaxWidth().height(6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (usageBreakdown.sessions.isNotEmpty()) {
                        item {
                            val filtered = if (selectedFilterPkg != null) {
                                usageBreakdown.sessions.filter { it.packageName == selectedFilterPkg }
                            } else {
                                usageBreakdown.sessions
                            }
                            val visibleSessions = if (showAllSessions) filtered else filtered.take(6)
                            val timeFmt = remember { android.text.format.DateFormat.getTimeFormat(context) }
                            val pm = context.packageManager
                            GroupedSection(
                                title = if (selectedFilterPkg != null) "Session Timeline (Filtered)" else "Session Timeline (${filtered.size})"
                            ) {
                                visibleSessions.forEach { sess ->
                                    val label = remember(sess.packageName) {
                                        if (sess.packageName.startsWith("webgame:")) {
                                            sess.packageName.removePrefix("webgame:")
                                        } else {
                                            runCatching {
                                                pm.getApplicationLabel(pm.getApplicationInfo(sess.packageName, 0)).toString()
                                            }.getOrDefault(sess.packageName)
                                        }
                                    }
                                    val startStr = timeFmt.format(java.util.Date(sess.startUtcMs))
                                    val endStr = timeFmt.format(java.util.Date(sess.endUtcMs))
                                    val mins = sess.durationMs / 60_000L
                                    val durStr = if (mins > 0) "${mins}m" else "${(sess.durationMs / 1000L).coerceAtLeast(1L)}s"
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                            Text(
                                                "$startStr – $endStr • ${sess.whereLabel}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        StatusPill(text = durStr, tone = StatusTone.INFO)
                                    }
                                }
                                if (filtered.size > 6) {
                                    TextButton(onClick = { showAllSessions = !showAllSessions }) {
                                        Text(if (showAllSessions) "Show fewer sessions ▴" else "Show all ${filtered.size} sessions ▾")
                                    }
                                }
                            }
                        }
                    }

                    item {
                        GroupedSection(title = "Take a Break (Save Point)") {
                            Text(
                                text = "Your daily timer pauses automatically whenever you close a game or lock your phone. Your time is kept. Save your game first.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusPill(
                                    text = "${leftMin}m Safe Today",
                                    tone = StatusTone.GOOD
                                )
                            }
                        }
                    }
                }

                // TAB 1: MY PLAN (Choices inside fixed caps)
                1 -> {
                    item {
                        GroupedSection(title = "Today's Shared Agreement") {
                            Text(
                                text = "Daily Play Limit: ${baseBudgetMin}m (${baseBudgetMin / 60}h ${baseBudgetMin % 60}m)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (holidayGraceMin > 0) {
                                StatusPill(
                                    text = "+${holidayGraceMin}m Holiday Grace Active (${budgetMin}m total)",
                                    tone = StatusTone.INFO
                                )
                                Text(
                                    text = "Extra +${holidayGraceMin}m is temporary holiday grace — your normal daily limit is ${baseBudgetMin}m.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = if (GameLockoutCoordinator.sleepSchedule.enabled)
                                    "Planned every day: ${GameLockoutCoordinator.sleepSchedule.name}."
                                else
                                    "Default Night Quiet: ${GameLockoutCoordinator.sleepSchedule.name}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Pick how early you want to hear that Night Quiet is about to start.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    item {
                        GroupedSection(title = "Wind-Down Reminder") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WindDownReminder.CHOICES.forEach { mins ->
                                    FilterChip(
                                        selected = windDownChoice == mins,
                                        onClick = {
                                            windDownChoice = mins
                                            WindDownReminder.setMinutesBefore(context, mins)
                                        },
                                        label = { Text("${mins}m before") }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        val agreement = remember { FamilyTrustAndPairing.loadAgreement(context) }
                        GroupedSection(title = "Trust Ladder & Privacy Promise") {
                            StatusPill(
                                text = "Stage: ${agreement.trustTier.label}",
                                tone = StatusTone.INFO
                            )
                            Text(
                                text = agreement.trustTier.description,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Shared Pledge: \"${agreement.parentPledge}\"",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Privacy Promise: OmniGuard only tracks your agreed focus pool and Night Quiet. In browsers it checks the web address to find games and YouTube. It never reads messages, photos, or schoolwork.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    item {
                        var restrictedLabels by remember { mutableStateOf<List<String>>(emptyList()) }
                        var statusQrToken by remember { mutableStateOf<String?>(null) }
                        LaunchedEffect(mainRule) {
                            withContext(Dispatchers.IO) {
                                val r = mainRule ?: GameLockoutCoordinator.ensureDefaultGamesPool(context)
                                val pm = context.packageManager
                                restrictedLabels = dao.getMembersForRule(r.ruleId).filter { !it.excluded }.map { m ->
                                    runCatching { pm.getApplicationLabel(pm.getApplicationInfo(m.packageName, 0)).toString() }
                                        .getOrDefault(m.packageName)
                                }
                            }
                        }
                        val visibleRestrictedLabels = if (GameLockoutCoordinator.isCountOnlyYoutubeEnabled(context)) {
                            restrictedLabels.filterNot { it.contains("YouTube", ignoreCase = true) }
                        } else restrictedLabels
                        GroupedSection(title = "Apps in Daily Plan (${visibleRestrictedLabels.size})") {
                            Text(
                                text = if (visibleRestrictedLabels.isEmpty()) "No apps added yet." else visibleRestrictedLabels.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(onClick = {
                                val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return@OutlinedButton
                                statusQrToken = ParentCommandEngine.signRestrictedApps(
                                    TotpEngine.decodeBase32(b32),
                                    ChildPhone.senderId(ParentCommandEngine.getPairId(context), ParentCommandEngine.getDeviceTag(context)),
                                    restrictedLabels,
                                    TrustedTimeClock.now().trustedUtcMs
                                ).toTokenString()
                            }) { Text("Share Restricted Apps QR") }
                            Text(
                                "Next to other children's phones, the Primary Phone lists this one as " +
                                    "${ChildPhone.labelOf(remember { ParentCommandEngine.getDeviceTag(context) })}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (statusQrToken != null) {
                                QrCodeCard(
                                    payload = statusQrToken!!,
                                    label = "Primary Phone scans to see restricted apps",
                                    sizeDp = 150.dp
                                )
                            }
                        }
                    }
                }

                // TAB 2: ASK / STYLE
                2 -> {
                    item {
                        var showCustomAsk by remember { mutableStateOf(false) }
                        GroupedSection(title = "Need More Time?") {
                            Text(
                                text = "Pick how much you need and tap Send — works over Wi-Fi, link, or QR.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                listOf(5, 15, 30, 60).forEach { mins ->
                                    FilterChip(
                                        selected = askMinutes == mins,
                                        onClick = { askMinutes = mins },
                                        label = { Text("+${mins}m", maxLines = 1) }
                                    )
                                }
                            }
                            TextButton(onClick = { showCustomAsk = !showCustomAsk }) {
                                Text(if (showCustomAsk) "Hide custom & note ▴" else "Custom minutes or note ▾")
                            }
                            if (showCustomAsk) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    OutlinedButton(onClick = { askMinutes = (askMinutes - 5).coerceAtLeast(5) }) {
                                        Text("-5m")
                                    }
                                    Text(
                                        text = "+${askMinutes} minutes",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    OutlinedButton(onClick = { askMinutes = (askMinutes + 5).coerceAtMost(120) }) {
                                        Text("+5m")
                                    }
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    listOf("Finishing match", "With friends", "Trade from tomorrow").forEach { r ->
                                        FilterChip(
                                            selected = askReason == r,
                                            onClick = { askReason = r },
                                            label = { Text(r, maxLines = 1) }
                                        )
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                        val req = ParentCommandEngine.buildSignedRequest(context, askMinutes, askReason, nowUtc)
                                        askQrPayload = req
                                        if (req != null) {
                                            FamilyOutbox.send(context, req)
                                        }
                                        askResult = if (req != null) {
                                            "Request for +${askMinutes}m is on its way (QR also ready below)."
                                        } else {
                                            "This phone is not paired yet. Ask your parent in person."
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Send +${askMinutes}m")
                                }
                                OutlinedButton(
                                    onClick = { showChildScanner = true },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Scan Pass QR")
                                }
                            }
                            if (todayCycleKey.isNotEmpty()) {
                                OutlinedButton(
                                    enabled = !borrowedToday,
                                    onClick = {
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
                                                GrantsLedger.borrowFromTomorrow(
                                                    context, rule, 15, TrustedTimeClock.now(context = context).trustedUtcMs
                                                )
                                            }
                                            if (ok) {
                                                borrowedToday = true
                                                borrowAdjMin += 15
                                                askResult = "Borrowed +15m from tomorrow's budget (once per day)."
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (borrowedToday) "Borrowed +15m from Tomorrow (Used Today)" else "Borrow +15m from Tomorrow")
                                }
                            }
                            if (askQrPayload != null) {
                                OutlinedButton(
                                    onClick = {
                                        ShareLinkUtils.shareTokenLink(context, "OmniMonitor Time Request (+${askMinutes}m)", askQrPayload!!)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Share Link via WhatsApp / SMS") }
                                QrCodeCard(
                                    payload = askQrPayload!!,
                                    label = "Primary Phone scans to respond (+${askMinutes}m)",
                                    sizeDp = 160.dp
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(p2pStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                OutlinedButton(onClick = {
                                    p2pMgr.startSyncSession(
                                        onState = { _, msg -> p2pStatus = msg },
                                        onStatusUpdated = { msg -> askResult = msg }
                                    )
                                }) { Text("Sync Wi-Fi") }
                            }
                            if (askResult != null) {
                                Text(
                                    text = askResult!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    item {
                        GroupedSection(title = "Customize My Look") {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                OmniThemeMode.entries.forEach { mode ->
                                    FilterChip(
                                        selected = settings.themeMode == mode,
                                        onClick = { onSelectThemeMode(mode) },
                                        label = { Text(mode.label, maxLines = 1) }
                                    )
                                }
                            }
                            SwitchRow(
                                checked = settings.useDynamicColor,
                                onCheckedChange = onToggleDynamicColor,
                                enabled = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                            ) {
                                Text("Wallpaper Accent Colors", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "OmniGuard • Calm Space",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {},
                            onLongClickLabel = "Open Primary Phone access",
                            onLongClick = { showParentDoor = true }
                        )
                )
            }
        }
    }
}
