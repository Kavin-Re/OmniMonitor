package com.omnimonitor.app.feature.lockout

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

@Composable
fun LockoutRoute(
    usageAccessGranted: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { AppDatabase.getInstance(context).lockDao() }

    val rules by dao.observeRules().collectAsState(initial = emptyList())
    val events by dao.observeLockEvents(30).collectAsState(initial = emptyList())
    val firewallState by LocalFirewallVpnService.state.collectAsState()
    val liveBanner by GameLockoutCoordinator.liveBanner.collectAsState()
    val liveServiceRunning by com.omnimonitor.app.core.monitoring.LiveMonitorService.isRunning.collectAsState()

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
    var manualPkgInput by remember { mutableStateOf("") }
    var sleepEnabled by remember { mutableStateOf(GameLockoutCoordinator.sleepSchedule.enabled) }
    var studyEnabled by remember { mutableStateOf(GameLockoutCoordinator.studySchedule.enabled) }
    var customRuleName by remember { mutableStateOf("") }
    var customRuleMins by remember { mutableStateOf("30") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    suspend fun refreshState() {
        withContext(Dispatchers.IO) {
            val defaultRule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            discoveredGames = GameLockoutCoordinator.discoverInstalledGames(context, defaultRule.ruleId)
            activeSuspensions = dao.getActiveSuspensions()
            activePipJournals = dao.getActivePipJournals()
            totpConfig = dao.getTotpConfig()
            val nowUtc = TrustedTimeClock.now().trustedUtcMs
            val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, defaultRule.zoneId, defaultRule.resetHour)
            usages = listOfNotNull(dao.getPoolUsage(defaultRule.ruleId, cycleKey))
            healthStatus = ProtectionHealthMonitor.evaluate(
                context = context,
                usageAccessGranted = usageAccessGranted,
                accessibilityWatcherEnabled = false,
                accessibilityExpected = false,
                heartbeatAgeMs = 0L
            )
        }
    }

    LaunchedEffect(Unit) {
        refreshState()
    }

    val partnerMode = totpConfig?.partnerMode == true
    val mainRule = rules.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }

    Column(modifier = modifier.fillMaxSize()) {
        LockoutScreen(
            rules = rules,
            usages = usages,
            activeSuspensions = activeSuspensions,
            activePipJournals = activePipJournals,
            partnerModeEnabled = partnerMode,
            drillModeEnabled = drillMode,
            onToggleDrillMode = { enabled ->
                drillMode = enabled
                GameLockoutCoordinator.drillModeEnabled = enabled
            },
            onReleaseAllLocks = {
                scope.launch {
                    val count = withContext(Dispatchers.IO) { GameLockoutCoordinator.releaseAllLocks(context) }
                    statusMessage = "Released $count lock/PiP entries."
                    refreshState()
                }
            },
            headerContent = {
                // Readiness & Live Polling Status
                if (!usageAccessGranted || !liveServiceRunning) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Enforcement Readiness", fontWeight = FontWeight.Bold)
                            if (!usageAccessGranted) {
                                Text("Usage Access is required to track game foreground time.", style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = {
                                    context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }) {
                                    Text("Grant Usage Access")
                                }
                            }
                            if (!liveServiceRunning) {
                                Text("Live 1.5s monitor is stopped (background checks run every 15m).", style = MaterialTheme.typography.bodySmall)
                                Button(onClick = {
                                    GameLockoutCoordinator.startEnforcementService(context)
                                    statusMessage = "Started Live 1.5s Enforcement Service."
                                }) {
                                    Text("Start Live 1.5s Guard")
                                }
                            }
                        }
                    }
                }

                if (liveBanner != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("Active Enforcement: ${liveBanner!!.action.name}", fontWeight = FontWeight.Bold)
                            Text("Package: ${liveBanner!!.packageName} • Remaining: ${liveBanner!!.remainingBudgetMs / 60_000L} min")
                        }
                    }
                }

                if (statusMessage != null) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(statusMessage!!, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }

                // Rule Controls + TOTP Gate
                if (mainRule != null) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Enable All Games Pool", fontWeight = FontWeight.SemiBold)
                                Switch(
                                    checked = mainRule.enabled,
                                    onCheckedChange = { wantEnabled ->
                                        scope.launch {
                                            val proposed = mainRule.copy(enabled = wantEnabled, updatedAtUtc = System.currentTimeMillis())
                                            val preCheck = LockPolicyEngine.authorizeLoosening(mainRule, proposed, authGranted = false)
                                            if (preCheck is PolicyMutationResult.Allowed) {
                                                withContext(Dispatchers.IO) { dao.upsertRule(preCheck.rule) }
                                                if (wantEnabled) GameLockoutCoordinator.startEnforcementService(context)
                                                statusMessage = if (wantEnabled) "Games Pool enabled + Live Guard started." else "Games Pool paused."
                                                refreshState()
                                            } else {
                                                val challenge = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyAndPersist(
                                                        dao,
                                                        totpInput,
                                                        TrustedTimeClock.now().trustedUtcMs,
                                                        android.os.SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (challenge.authorized) {
                                                    val allowed = LockPolicyEngine.authorizeLoosening(mainRule, proposed, authGranted = true)
                                                    if (allowed is PolicyMutationResult.Allowed) {
                                                        withContext(Dispatchers.IO) { dao.upsertRule(allowed.rule) }
                                                        statusMessage = "Games Pool updated (${challenge.message})."
                                                        refreshState()
                                                    }
                                                } else {
                                                    statusMessage = "Loosening gated: ${challenge.message}"
                                                }
                                            }
                                        }
                                    }
                                )
                            }

                            Text("Daily Budget Presets (tightening instant; loosening gated by TOTP):", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0, 15, 30, 60, 120).forEach { mins ->
                                    FilterChip(
                                        selected = mainRule.dailyBudgetMs == mins * 60_000L,
                                        onClick = {
                                            scope.launch {
                                                val proposed = mainRule.copy(dailyBudgetMs = mins * 60_000L, updatedAtUtc = System.currentTimeMillis())
                                                val preCheck = LockPolicyEngine.authorizeLoosening(mainRule, proposed, authGranted = false)
                                                if (preCheck is PolicyMutationResult.Allowed) {
                                                    withContext(Dispatchers.IO) { dao.upsertRule(preCheck.rule) }
                                                    statusMessage = "Budget tightened to ${mins}m/day."
                                                    refreshState()
                                                } else {
                                                    val challenge = withContext(Dispatchers.IO) {
                                                        TotpVerificationService.verifyAndPersist(
                                                            dao,
                                                            totpInput,
                                                            TrustedTimeClock.now().trustedUtcMs,
                                                            android.os.SystemClock.elapsedRealtime()
                                                        )
                                                    }
                                                    if (challenge.authorized) {
                                                        val allowed = LockPolicyEngine.authorizeLoosening(mainRule, proposed, authGranted = true)
                                                        if (allowed is PolicyMutationResult.Allowed) {
                                                            withContext(Dispatchers.IO) { dao.upsertRule(allowed.rule) }
                                                            statusMessage = "Budget set to ${mins}m/day (${challenge.message})."
                                                            refreshState()
                                                        }
                                                    } else {
                                                        statusMessage = "Increasing budget gated: ${challenge.message}"
                                                    }
                                                }
                                            }
                                        },
                                        label = { Text("${mins}m") }
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Gaming Domain Pack (VPN DNS Flag)", style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = firewallState.gamingDomainPackEnabled,
                                    onCheckedChange = { LocalFirewallVpnService.setGamingDomainPackEnabled(it) }
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Sleep Lockout (22:30–06:30)", style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = sleepEnabled,
                                    onCheckedChange = { on ->
                                        sleepEnabled = on
                                        GameLockoutCoordinator.setScheduleEnabled(context, "sleep", on)
                                    }
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Study Lockout (09:00–12:00)", style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = studyEnabled,
                                    onCheckedChange = { on ->
                                        studyEnabled = on
                                        GameLockoutCoordinator.setScheduleEnabled(context, "study", on)
                                    }
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = manualPkgInput,
                                    onValueChange = { manualPkgInput = it },
                                    label = { Text("Add package (e.g. com.example.game)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                Button(onClick = {
                                    val pkg = manualPkgInput.trim()
                                    if (pkg.isNotEmpty()) {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                GameLockoutCoordinator.setAppPoolMembership(
                                                    context,
                                                    GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                    pkg,
                                                    true
                                                )
                                            }
                                            manualPkgInput = ""
                                            statusMessage = "Added $pkg to Games Pool (if non-protected)."
                                            refreshState()
                                        }
                                    }
                                }) {
                                    Text("Add")
                                }
                            }
                        }
                    }
                }

                // Cross-Device TOTP Setup & Verification
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Cross-Device TOTP & Partner Mode", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = totpInput,
                            onValueChange = { totpInput = it },
                            label = { Text("6-digit TOTP or Recovery Code") },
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
                                                id = 1,
                                                enabled = true,
                                                partnerMode = false,
                                                algorithm = "SHA1",
                                                digits = 6,
                                                periodSeconds = 30,
                                                keystoreAlias = TotpEngine.KEYSTORE_ALIAS,
                                                encryptedSecretBase64 = enc,
                                                ivBase64 = iv,
                                                lastAcceptedStep = -1L,
                                                failedAttempts = 0,
                                                lockoutUntilUtc = 0L,
                                                updatedAtUtc = System.currentTimeMillis()
                                            )
                                        )
                                        setupSecretBase32 = b32
                                        setupRecoveryCodes = plainCodes
                                    }
                                    statusMessage = "TOTP configured! Scan secret on your second device and save recovery codes offline."
                                    refreshState()
                                }
                            }) {
                                Text(if (totpConfig?.enabled == true) "Rotate TOTP" else "Setup TOTP")
                            }
                            if (totpConfig?.enabled == true) {
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            totpConfig?.let { dao.upsertTotpConfig(it.copy(partnerMode = !it.partnerMode)) }
                                        }
                                        setupSecretBase32 = null
                                        refreshState()
                                    }
                                }) {
                                    Text(if (partnerMode) "Partner: ON" else "Partner: OFF")
                                }
                            }
                        }

                        if (!partnerMode && setupSecretBase32 != null) {
                            val otpUri = TotpEngine.buildOtpAuthUri("User", "OmniMonitor", setupSecretBase32!!)
                            Text("Secret (shown once): $setupSecretBase32", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            Text("Recovery codes: ${setupRecoveryCodes.joinToString(", ")}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("OmniMonitor TOTP URI", otpUri))
                                    statusMessage = "Copied otpauth:// URI to clipboard."
                                }) {
                                    Text("Copy URI")
                                }
                                OutlinedButton(onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(otpUri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }.onFailure {
                                        statusMessage = "No authenticator app found; copy the URI/secret manually."
                                    }
                                }) {
                                    Text("Open Authenticator")
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                    val challenge = withContext(Dispatchers.IO) {
                                        TotpVerificationService.verifyAndPersist(
                                            dao,
                                            totpInput,
                                            nowUtc,
                                            android.os.SystemClock.elapsedRealtime()
                                        )
                                    }
                                    if (challenge.authorized) {
                                        val pass = TimedPassAndFriction.createTimedPass(
                                            GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                            15,
                                            nowUtc,
                                            "runtime"
                                        )
                                        withContext(Dispatchers.IO) { dao.upsertTimer(pass) }
                                        statusMessage = "15-min Timed Pass granted (${challenge.message})."
                                    } else {
                                        statusMessage = "Timed Pass requires TOTP: ${challenge.message}"
                                    }
                                }
                            }) {
                                Text("15m Pass")
                            }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                    val bg = TimedPassAndFriction.createBreakGlassTimer(
                                        GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                        nowUtc,
                                        "runtime"
                                    )
                                    withContext(Dispatchers.IO) { dao.upsertTimer(bg) }
                                    statusMessage = "24h Break-Glass timer started."
                                }
                            }) {
                                Text("24h Break-Glass")
                            }
                            OutlinedButton(onClick = {
                                val csv = PartnerDigestExporter.exportPrivacyMinimalCsv(rules, usages, events)
                                statusMessage = "Partner Digest CSV (${csv.lines().size - 1} rows) ready."
                            }) {
                                Text("Digest CSV")
                            }
                        }
                    }
                }

                // Create Custom Rule
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Create Custom Rule", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = customRuleName,
                                onValueChange = { customRuleName = it },
                                label = { Text("Rule Name (e.g. Social)") },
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
                                    withContext(Dispatchers.IO) {
                                        GameLockoutCoordinator.createCustomRule(context, customRuleName, mins)
                                    }
                                    customRuleName = ""
                                    statusMessage = "Created custom rule ($mins m/day)."
                                    refreshState()
                                }
                            }) {
                                Text("Create")
                            }
                        }
                    }
                }

                // Protection Health & Detected Games
                if (healthStatus != null) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Protection Health", fontWeight = FontWeight.SemiBold)
                            Text("Shizuku T2: ${if (ShizukuShellExecutor.isShizukuAvailable()) "Connected" else "Unavailable (T1 overlay/redirect mode)"}")
                            if (healthStatus!!.coverageLimitedProfileOnly) {
                                Text(healthStatus!!.coverageNote!!, style = MaterialTheme.typography.bodySmall)
                            }
                            if (healthStatus!!.protectionDegraded) {
                                Text("DEGRADED: ${healthStatus!!.degradedReasons.joinToString()}", color = MaterialTheme.colorScheme.error)
                            }
                            Text(healthStatus!!.deviceAdminLabel, style = MaterialTheme.typography.bodySmall)
                            if (!Settings.canDrawOverlays(context)) {
                                OutlinedButton(onClick = {
                                    context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }) {
                                    Text("Grant Display Over Other Apps (T1)")
                                }
                            }
                        }
                    }
                }

                if (discoveredGames.isNotEmpty()) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Detected Games (${discoveredGames.size})", fontWeight = FontWeight.SemiBold)
                            discoveredGames.take(15).forEach { game ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(game.label, style = MaterialTheme.typography.bodyMedium)
                                        Text("${game.packageName} • ${game.classification.name}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Switch(
                                        checked = game.includedInPool,
                                        onCheckedChange = { include ->
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    GameLockoutCoordinator.setAppPoolMembership(
                                                        context,
                                                        GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                                        game.packageName,
                                                        include
                                                    )
                                                }
                                                refreshState()
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                if (events.isNotEmpty()) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Recent Lock Events (${events.size})", fontWeight = FontWeight.SemiBold)
                            events.take(8).forEach { ev ->
                                Text("${ev.eventType}: ${ev.packageName ?: ev.ruleId ?: "system"} — ${ev.detail}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        )
    }
}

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
    modifier: Modifier = Modifier,
    headerContent: (@Composable () -> Unit)? = null
) {
    val context = LocalContext.current
    var showAdbRecoverySheet by remember { mutableStateOf(false) }

    // Apply FLAG_SECURE when Partner Mode is enabled
    DisposableEffect(partnerModeEnabled) {
        val window = (context as? Activity)?.window
        if (partnerModeEnabled) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (partnerModeEnabled) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Game Lockout & Focus Guard",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Union pooled budgets, DST-safe cycles, TOTP loosening gate & emergency recovery.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (headerContent != null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    headerContent()
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Drill Mode (Rehearsal)", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Simulates warnings & lock prompts without suspending apps.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(checked = drillModeEnabled, onCheckedChange = onToggleDrillMode)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onReleaseAllLocks) {
                            Text("Release All OmniMonitor Locks")
                        }
                        OutlinedButton(onClick = { showAdbRecoverySheet = !showAdbRecoverySheet }) {
                            Text(if (showAdbRecoverySheet) "Hide ADB Sheet" else "ADB Recovery")
                        }
                    }
                }
            }
        }

        if (showAdbRecoverySheet) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("ADB Emergency Recovery Commands", fontWeight = FontWeight.Bold)
                        val cmds = buildList {
                            if (activeSuspensions.isEmpty()) {
                                add("adb shell pm unsuspend --user 0 <package>")
                            } else {
                                activeSuspensions.forEach {
                                    add("adb shell pm unsuspend --user ${it.userSerial} ${it.packageName}")
                                }
                            }
                            if (activePipJournals.isEmpty()) {
                                add("adb shell cmd appops set --uid <uid> PICTURE_IN_PICTURE allow")
                            } else {
                                activePipJournals.forEach {
                                    add("adb shell cmd appops set --uid ${it.uid} PICTURE_IN_PICTURE allow # ${it.packageName}")
                                }
                            }
                        }
                        cmds.forEach { cmd ->
                            Text(cmd, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        items(rules, key = { it.ruleId }) { rule ->
            val usage = usages.firstOrNull {
                it.ruleId == rule.ruleId && it.packageName == LockPolicyEngine.UNION_PACKAGE
            }
            val usedMin = (usage?.usedMs ?: 0L) / 60_000L
            val budgetMin = rule.dailyBudgetMs / 60_000L
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(rule.name, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text("Used: $usedMin / $budgetMin min • Reset: ${rule.resetHour}:00 (${rule.zoneId})")
                    Text(
                        text = "Status: ${if (rule.enabled) "Active" else "Paused"} • Strict: ${rule.strictMode}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}
