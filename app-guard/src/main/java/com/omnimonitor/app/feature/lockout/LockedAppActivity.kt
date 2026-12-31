package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.qr.QrCodeCard
import com.omnimonitor.app.core.qr.QrScannerDialog
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import com.omnimonitor.app.ui.theme.OmniMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen overlay activity shown when a locked or paused package comes to the foreground.
 * Protected with FLAG_SECURE so TOTP inputs and recovery codes cannot be captured by screenshots.
 */
class LockedAppActivity : ComponentActivity() {
    private var intentState by mutableStateOf<Intent?>(null)
    private val isSelfTest: Boolean get() = intentState?.getBooleanExtra(EXTRA_SELF_TEST, false) == true
    private var ruleIdState by mutableStateOf(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
    private var pkgNameState by mutableStateOf("unknown")
    private var reasonState by mutableStateOf("Daily time budget reached")
    private var isMindfulPauseState by mutableStateOf(false)
    private var isLaunchPromptState by mutableStateOf(false)
    private var isSharedChooserState by mutableStateOf(false)
    private var sharedRemainingMinState by mutableIntStateOf(0)
    private var launchBudgetMinState by mutableIntStateOf(90)
    private var sharedZeroBudgetState by mutableStateOf(false)

    private fun applyIntentExtras(intent: Intent?) {
        intentState = intent
        ruleIdState = intent?.getStringExtra(EXTRA_RULE_ID) ?: GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
        pkgNameState = intent?.getStringExtra(EXTRA_PACKAGE_NAME) ?: "unknown"
        reasonState = intent?.getStringExtra(EXTRA_REASON) ?: "Daily time budget reached"
        isMindfulPauseState = intent?.getBooleanExtra(EXTRA_MINDFUL_PAUSE, false) ?: false
        isLaunchPromptState = intent?.getBooleanExtra(EXTRA_LAUNCH_PROMPT, false) ?: false
        isSharedChooserState = intent?.getBooleanExtra(EXTRA_SHARED_CHOOSER, false) ?: false
        sharedRemainingMinState = intent?.getIntExtra(EXTRA_REMAINING_MINUTES, 0) ?: 0
        launchBudgetMinState = intent?.getIntExtra(EXTRA_BUDGET_MINUTES, 90) ?: 90
        sharedZeroBudgetState = intent?.getBooleanExtra(EXTRA_SHARED_ZERO_BUDGET, false) ?: false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentExtras(intent)
    }

    override fun onResume() {
        super.onResume()
        BlockerLauncher.onLockScreenVisible(true)
        if (isSelfTest) LockSelfTest.onLockScreenShown()
        if (isLaunchPromptState) GameLaunchPromptManager.onPromptVisible(pkgNameState)
        // A lock screen in half of the display leaves the locked app usable in the other half.
        if (isInMultiWindowMode) leaveSplitScreen()
    }

    override fun onPause() {
        BlockerLauncher.onLockScreenVisible(false)
        GameLaunchPromptManager.onPromptHidden()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // Left with the Home gesture, the recent apps or the power button. An old dialog must not wait in the background.
        if (isLaunchPromptState && !isFinishing && !isChangingConfigurations) {
            GameLaunchPromptManager.markDeclined(pkgNameState)
            finish()
        }
    }

    private fun leaveSplitScreen() {
        // The launch dialog locks nothing, so it does not take the other app away either.
        if (isLaunchPromptState) continueToApp() else goHome()
    }

    private fun continueToApp() {
        GameLaunchPromptManager.markAcknowledged(pkgNameState)
        finish()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean) {
        super.onMultiWindowModeChanged(isInMultiWindowMode)
        if (isInMultiWindowMode) leaveSplitScreen()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        applyIntentExtras(intent)

        setContent {
            BackHandler { if (isSelfTest) finish() else goHome() }
            val ruleId = ruleIdState
            val pkgName = pkgNameState
            val reason = reasonState
            val isMindfulPause = isMindfulPauseState
            val isSharedChooser = isSharedChooserState
            val sharedRemainingMin = sharedRemainingMinState
            val sharedZeroBudget = sharedZeroBudgetState
            val prefs = remember { DataPlanPreferences(applicationContext) }
            val planSettings by prefs.settings.collectAsState(initial = DataPlanSettings())
            OmniMonitorTheme(
                themeMode = planSettings.themeMode,
                useDynamicColor = planSettings.useDynamicColor
            ) {
                if (isSelfTest) {
                    SelfTestScreen(onDone = ::finish)
                    return@OmniMonitorTheme
                }
                guardSurface(intentState)?.let { surface ->
                    OwnerPageScreen(surface, onAllowed = ::finish, onLeave = ::goHome)
                    return@OmniMonitorTheme
                }
                val scope = rememberCoroutineScope()
                var totpCode by remember { mutableStateOf("") }
                var useRecoveryText by remember { mutableStateOf(false) }
                var feedback by remember { mutableStateOf<String?>(null) }
                var showPassScanner by remember { mutableStateOf(false) }
                var askQrToken by remember { mutableStateOf<String?>(null) }
                var askMinutes by remember { mutableIntStateOf(15) }
                var countdownSec by remember(intentState) { mutableIntStateOf(if (isMindfulPause) 10 else 0) }
                val sem = LocalOmniSemanticColors.current

                val context = LocalContext.current
                val (appLabel, appIconBitmap) = remember(pkgName) {
                    if (pkgName.startsWith("webgame:")) {
                        val domain = pkgName.removePrefix("webgame:")
                        val label = if (SharedAppSessionManager.isSharedTarget(pkgName)) "YouTube ($domain)" else domain
                        label to null
                    } else {
                        try {
                            val pm = context.packageManager
                            val info = pm.getApplicationInfo(pkgName, 0)
                            val label = pm.getApplicationLabel(info).toString()
                            val bmp = pm.getApplicationIcon(info).toBitmap(96, 96).asImageBitmap()
                            label to bmp
                        } catch (_: Throwable) {
                            pkgName to null
                        }
                    }
                }

                LaunchedEffect(intentState) {
                    while (countdownSec > 0) {
                        delay(1_000L)
                        countdownSec--
                    }
                }

                if (isLaunchPromptState) {
                    LaunchPromptScreen(
                        appLabel = appLabel,
                        appIcon = appIconBitmap,
                        timeLeft = TimeLeft(sharedRemainingMin, launchBudgetMinState),
                        onKeepFocus = ::goHome,
                        onContinue = ::continueToApp
                    )
                    return@OmniMonitorTheme
                }

                // Locks that come from no rule, such as protected settings pages, carry no rule id.
                val explained = intentState?.hasExtra(EXTRA_RULE_ID) == true && !isMindfulPause &&
                    (!isSharedChooser || sharedZeroBudget)
                var explanation by remember(intentState) { mutableStateOf<Pair<LockExplanation, String>?>(null) }
                LaunchedEffect(intentState) {
                    if (explained) {
                        explanation = withContext(Dispatchers.IO) {
                            val nowUtc = TrustedTimeClock.now(context = applicationContext).trustedUtcMs
                            LockExplanation.load(applicationContext, ruleId, nowUtc)?.let { it to it.opensAgain(nowUtc) }
                        }
                    }
                }

                // Auto-unlock as soon as a Wi-Fi / Relay pass arrives from the Primary Phone
                LaunchedEffect(ruleId, isMindfulPause) {
                    if (isMindfulPause) return@LaunchedEffect
                    val dao = AppDatabase.getInstance(applicationContext).lockDao()
                    while (true) {
                        delay(2_000L)
                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                        val activePass = withContext(Dispatchers.IO) {
                            dao.getActiveTimers().any {
                                it.ruleId == ruleId &&
                                    it.expiresAtUtc > nowUtc &&
                                    (it.timerType == "PASS" || it.timerType == "BREAK_GLASS")
                            }
                        }
                        if (activePass) {
                            withContext(Dispatchers.IO) {
                                GameLockoutCoordinator.currentlyLockedPackages = emptySet()
                                GameLockoutCoordinator.tickEnforcement(applicationContext)
                            }
                            finish()
                            break
                        }
                    }
                }

                val breathScale by animateFloatAsState(
                    targetValue = if (countdownSec % 2 == 0) 1.12f else 0.90f,
                    animationSpec = OmniMotion.spatialSpring,
                    label = "breathingHalo"
                )

                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isMindfulPause) 110.dp else 80.dp)
                                .then(if (isMindfulPause) Modifier.scale(breathScale) else Modifier)
                                .clip(CircleShape)
                                .background(
                                    if (isMindfulPause) sem.infoContainer else sem.warningContainer
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (appIconBitmap != null) {
                                Image(
                                    bitmap = appIconBitmap,
                                    contentDescription = appLabel,
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                            } else {
                                Text(
                                    text = appLabel.take(1).uppercase(),
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        Spacer(Modifier.height(16.dp))
                        StatusPill(
                            text = when {
                                isSharedChooser -> "Shared App"
                                isMindfulPause -> "Mindful Pause"
                                else -> "Saved for Later"
                            },
                            tone = if (isMindfulPause || isSharedChooser) StatusTone.INFO else StatusTone.WARNING
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = when {
                                isSharedChooser -> "Choose Session for $appLabel"
                                isMindfulPause -> "Take a 10-Second Breath"
                                else -> "$appLabel is Resting"
                            },
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (isMindfulPause)
                                "Inhale slowly… ${countdownSec}s remaining before deciding."
                            else
                                reason,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )

                        if (isMindfulPause && intentState?.hasExtra(EXTRA_REMAINING_MINUTES) == true) {
                            Spacer(Modifier.height(10.dp))
                            val left = TimeLeft(sharedRemainingMin, launchBudgetMinState)
                            StatusPill(text = "${left.short} left ${left.ofLimit}", tone = left.tone)
                        }

                        explanation?.let { (lock, opensAgain) ->
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = "Rule: ${lock.ruleName}\n${lock.cause}. $opensAgain",
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (ParentCommandEngine.getPairedSecretBase32(applicationContext) != null) {
                                    "You can ask for more time, use a pass or go Home."
                                } else {
                                    "You can use a pass or go Home."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        Spacer(Modifier.height(22.dp))
                        GroupedSection {
                            if (isSharedChooser) {
                                var adultPin by remember { mutableStateOf("") }
                                var selectedDuration by remember { mutableStateOf(AdultSessionDuration.UNTIL_CLOSE) }
                                var chooserError by remember { mutableStateOf<String?>(null) }

                                OutlinedTextField(
                                    value = adultPin,
                                    onValueChange = { adultPin = it.take(20) },
                                    label = { Text("Quick PIN, TOTP, or Recovery Code") },
                                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                if (chooserError != null) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = chooserError!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = sem.critical
                                    )
                                }
                                Spacer(Modifier.height(8.dp))

                                if (!sharedZeroBudget && sharedRemainingMin > 0) {
                                    var selectedIntentionMin by remember { mutableStateOf<Int?>(15.takeIf { sharedRemainingMin > 15 }) }
                                    var chooserPauseSec by remember(isSharedChooser, pkgName) {
                                        mutableIntStateOf(if (GameLockoutCoordinator.mindfulPauseEnabled) 5 else 0)
                                    }
                                    LaunchedEffect(chooserPauseSec) {
                                        if (chooserPauseSec > 0) {
                                            delay(1000L)
                                            chooserPauseSec -= 1
                                        }
                                    }
                                    Text(
                                        "Session intention (optional limit):",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(5 to "5m", 15 to "15m", null to "Full").forEach { (mins, label) ->
                                            val isSelected = selectedIntentionMin == mins
                                            if (isSelected) {
                                                Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(label) }
                                            } else {
                                                OutlinedButton(onClick = { selectedIntentionMin = mins }, modifier = Modifier.weight(1f)) { Text(label) }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Button(
                                        enabled = chooserPauseSec == 0,
                                        onClick = {
                                            SharedAppSessionManager.startChildCountedSession(
                                                targetKey = pkgName,
                                                intentionMinutes = selectedIntentionMin
                                            )
                                            finish()
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            if (chooserPauseSec > 0) {
                                                "Take a breath (${chooserPauseSec}s)…"
                                            } else {
                                                val tag = selectedIntentionMin?.let { "${it}m goal" } ?: "full budget"
                                                "Continue ($tag • ${sharedRemainingMin}m left)"
                                            }
                                        )
                                    }
                                } else {
                                    val isSchedReason = reason.contains("Night Quiet", ignoreCase = true) ||
                                        reason.contains("Study", ignoreCase = true)
                                    Text(
                                        text = if (isSchedReason) {
                                            "Night Quiet / Study is active. Start an Adult Session or unlock +15m with Quick PIN / TOTP / Recovery Code."
                                        } else {
                                            "Daily budget is at 0m. Start an Adult Session or unlock +15m with Quick PIN / TOTP / Recovery Code."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = sem.warning
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                val res = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        applicationContext,
                                                        dao,
                                                        adultPin,
                                                        nowUtc,
                                                        SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (res.authorized) {
                                                    val pass = TimedPassAndFriction.createTimedPass(ruleId, 15, nowUtc, "chooser_unlock")
                                                    withContext(Dispatchers.IO) {
                                                        GrantsLedger.startPass(applicationContext, pass)
                                                        GameLockoutCoordinator.releaseAllLocks(applicationContext)
                                                    }
                                                    SharedAppSessionManager.startChildCountedSession(pkgName)
                                                    finish()
                                                } else {
                                                    chooserError = res.message.ifBlank { "Enter Quick PIN, TOTP, or Recovery Code below." }
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("Unlock +15m (PIN / TOTP)") }
                                    if (ParentCommandEngine.getPairedSecretBase32(applicationContext) != null) {
                                        Spacer(Modifier.height(6.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            OutlinedButton(
                                                onClick = {
                                                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                    val req = ParentCommandEngine.buildSignedRequest(applicationContext, 15, "Extra time for $appLabel", nowUtc)
                                                    if (req != null) {
                                                        FamilyOutbox.send(applicationContext, req)
                                                        chooserError = "Request for +15m is on its way."
                                                    }
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("Ask +15m") }
                                            OutlinedButton(
                                                onClick = { showPassScanner = true },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("Scan Pass QR") }
                                        }
                                    }
                                }

                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "Adult Session (Quick PIN)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Uncounted — excluded from quota, Session Timeline, and Focus Streak.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    listOf(
                                        AdultSessionDuration.UNTIL_CLOSE,
                                        AdultSessionDuration.UNTIL_LOCK
                                    ).forEach { dur ->
                                        val selected = selectedDuration == dur
                                        if (selected) {
                                            Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(dur.label) }
                                        } else {
                                            OutlinedButton(
                                                onClick = { selectedDuration = dur },
                                                modifier = Modifier.weight(1f)
                                            ) { Text(dur.label) }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    listOf(
                                        AdultSessionDuration.MIN_15,
                                        AdultSessionDuration.MIN_30,
                                        AdultSessionDuration.MIN_60
                                    ).forEach { dur ->
                                        val selected = selectedDuration == dur
                                        if (selected) {
                                            Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(dur.label) }
                                        } else {
                                            OutlinedButton(
                                                onClick = { selectedDuration = dur },
                                                modifier = Modifier.weight(1f)
                                            ) { Text(dur.label) }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { goHome() },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Back") }
                                    Button(
                                        onClick = {
                                            scope.launch {
                                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                val res = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        applicationContext,
                                                        dao,
                                                        adultPin,
                                                        nowUtc,
                                                        SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (res.authorized) {
                                                    SharedAppSessionManager.startAdultSession(
                                                        context = applicationContext,
                                                        targetKey = pkgName,
                                                        duration = selectedDuration
                                                    )
                                                    finish()
                                                } else {
                                                    chooserError = res.message
                                                }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Start Adult Session") }
                                }
                                if (pkgName.startsWith("webgame:")) {
                                    Spacer(Modifier.height(6.dp))
                                    OutlinedButton(
                                        onClick = {
                                            val browserPkg = UrlBarGamingWatcher.lastMatch.value?.browserPackage
                                            if (browserPkg != null) {
                                                UrlBarGamingWatcher.onAddressCleared(browserPkg)
                                            }
                                            val newTabIntent = Intent(
                                                Intent.ACTION_VIEW,
                                                android.net.Uri.parse("https://www.google.com")
                                            ).apply {
                                                if (browserPkg != null) setPackage(browserPkg)
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            runCatching { startActivity(newTabIntent) }
                                            finish()
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("Use Browser Normally (New Tab)") }
                                }
                            } else if (isMindfulPause) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = { goHome() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Keep Focus")
                                    }
                                    OutlinedButton(
                                        enabled = countdownSec == 0,
                                        onClick = { finish() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(if (countdownSec > 0) "Wait ${countdownSec}s" else "Open Anyway")
                                    }
                                }
                            } else {
                                if (!useRecoveryText) {
                                    val hasLocalPin = remember { ParentCommandEngine.hasLocalParentPin(applicationContext) }
                                    val isSoloUnpaired = remember {
                                        ParentCommandEngine.getRole(applicationContext) == DeviceRole.STANDALONE &&
                                            ParentCommandEngine.getPairedSecretBase32(applicationContext) == null
                                    }
                                    Text(
                                        text = when {
                                            isSoloUnpaired && hasLocalPin -> "Enter Quick PIN for a 15m pass"
                                            isSoloUnpaired -> "Set a Quick PIN in Focus Guard to unlock"
                                            hasLocalPin -> "Enter Quick PIN or 6-digit TOTP for a 15m pass"
                                            else -> "Enter 6-digit Primary Phone TOTP for a 15m pass"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    SegmentedOtpRow(
                                        code = totpCode,
                                        onCodeChange = { next ->
                                            totpCode = next.filter { it.isDigit() }.take(8)
                                        }
                                    )
                                } else {
                                    OutlinedTextField(
                                        value = totpCode,
                                        onValueChange = { totpCode = it },
                                        label = { Text("Recovery Code (e.g. ABCD-1234)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                TextButton(
                                    onClick = {
                                        useRecoveryText = !useRecoveryText
                                        totpCode = ""
                                    }
                                ) {
                                    Text(if (useRecoveryText) "Use 6-digit TOTP instead" else "Use a recovery code instead")
                                }

                                if (feedback != null) {
                                    Text(
                                        text = feedback!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = sem.critical
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            scope.launch {
                                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                val outcome = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        applicationContext, dao, totpCode, nowUtc, SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (outcome.authorized) {
                                                    val pass = TimedPassAndFriction.createTimedPass(ruleId, 15, nowUtc, "runtime")
                                                    withContext(Dispatchers.IO) {
                                                        GrantsLedger.startPass(applicationContext, pass)
                                                        GameLockoutCoordinator.releaseAllLocks(applicationContext)
                                                        GameLockoutCoordinator.tickEnforcement(applicationContext)
                                                    }
                                                    finish()
                                                } else {
                                                    feedback = outcome.message
                                                }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Unlock 15m")
                                    }
                                    OutlinedButton(
                                        onClick = { goHome() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Go Home")
                                    }
                                }
                                val isManagedChild = remember {
                                    ParentCommandEngine.getRole(applicationContext) == DeviceRole.CHILD_MANAGED ||
                                        SelfProtection.isChildPhone(applicationContext)
                                }
                                if (!isManagedChild) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                val outcome = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyWithPinOrTotp(
                                                        applicationContext, dao, totpCode, nowUtc, SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (outcome.authorized) {
                                                    withContext(Dispatchers.IO) {
                                                        ParentModeManager.startParentMode(applicationContext)
                                                        GameLockoutCoordinator.releaseAllLocks(applicationContext)
                                                        GameLockoutCoordinator.tickEnforcement(applicationContext)
                                                    }
                                                    finish()
                                                } else {
                                                    feedback = outcome.message
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Parent Mode (Until Lock)")
                                    }
                                }
                                if (!isManagedChild &&
                                    !ParentModeManager.isChildSharesFingerprint(applicationContext) &&
                                    com.omnimonitor.app.core.security.AppLockGuard.canAuthenticateStrong(applicationContext)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            com.omnimonitor.app.core.security.AppLockGuard.promptBiometricOwnerOnly(
                                                activity = this@LockedAppActivity,
                                                onUnlocked = {
                                                    scope.launch {
                                                        val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                        val pass = TimedPassAndFriction.createTimedPass(ruleId, 15, nowUtc, "owner_biometric")
                                                        withContext(Dispatchers.IO) {
                                                            GrantsLedger.startPass(applicationContext, pass)
                                                            GameLockoutCoordinator.releaseAllLocks(applicationContext)
                                                        }
                                                        finish()
                                                    }
                                                },
                                                onError = { err -> feedback = err }
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Phone Owner? Unlock with Fingerprint")
                                    }
                                }
                                val isPairedFamily = remember {
                                    ParentCommandEngine.getRole(applicationContext) == DeviceRole.CHILD_MANAGED ||
                                        ParentCommandEngine.getPairedSecretBase32(applicationContext) != null
                                }
                                if (isPairedFamily) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(5, 15, 30, 60).forEach { mins ->
                                            androidx.compose.material3.FilterChip(
                                                selected = askMinutes == mins,
                                                onClick = { askMinutes = mins },
                                                label = { Text("+${mins}m", maxLines = 1) },
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = { showPassScanner = true },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Scan Pass QR")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                val req = ParentCommandEngine.buildSignedRequest(applicationContext, askMinutes, "Extra time for $appLabel", nowUtc)
                                                if (req != null) {
                                                    FamilyOutbox.send(applicationContext, req)
                                                    askQrToken = req
                                                    feedback = "Request for +${askMinutes}m is on its way. This unlocks by itself once approved."
                                                } else {
                                                    feedback = "Ask Primary Phone for their 6-digit code."
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Send +${askMinutes}m")
                                        }
                                    }
                                }
                                if (askQrToken != null) {
                                    OutlinedButton(
                                        onClick = {
                                            ShareLinkUtils.shareTokenLink(applicationContext, "OmniGuard Time Request (+${askMinutes}m)", askQrToken!!)
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("Share Link via WhatsApp / SMS") }
                                    QrCodeCard(
                                        payload = askQrToken!!,
                                        label = "Primary Phone scans this to approve",
                                        sizeDp = 150.dp
                                    )
                                }
                            }
                        }
                    }
                }
                if (showPassScanner) {
                    QrScannerDialog(
                        title = "Scan Primary Phone Pass QR",
                        hint = "Scan a +5m / +15m / +30m pass QR from the Primary Phone.",
                        onScanned = { raw ->
                            scope.launch {
                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                val outcome = withContext(Dispatchers.IO) {
                                    QrPairingAndCommandHandler.handleScannedPayload(
                                        applicationContext, dao, raw, TrustedTimeClock.now().trustedUtcMs, ownerAuthorized = false
                                    )
                                }
                                if (outcome is QrFamilyOutcome.CommandApplied) {
                                    withContext(Dispatchers.IO) {
                                        GameLockoutCoordinator.currentlyLockedPackages = emptySet()
                                        GameLockoutCoordinator.tickEnforcement(applicationContext)
                                    }
                                    finish()
                                } else if (outcome is QrFamilyOutcome.Rejected) {
                                    feedback = outcome.reason
                                }
                            }
                        },
                        onDismiss = { showPassScanner = false }
                    )
                }
            }
        }
    }

    private fun goHome() {
        if (isLaunchPromptState) GameLaunchPromptManager.markDeclined(pkgNameState)
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(home)
        finish()
    }

    companion object {
        const val EXTRA_GUARD_SURFACE = "extra_guard_surface"

        /** Puts the owner check in front of a system page. */
        fun ownerPageIntent(context: Context, surface: GuardSurface, packageName: String): Intent =
            Intent(context, LockedAppActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_GUARD_SURFACE, surface.name)
                putExtra(EXTRA_PACKAGE_NAME, packageName)
                putExtra(EXTRA_REASON, surface.explanation)
            }

        private fun guardSurface(intent: Intent?): GuardSurface? =
            intent?.getStringExtra(EXTRA_GUARD_SURFACE)?.let { name -> GuardSurface.entries.firstOrNull { it.name == name } }

        const val EXTRA_RULE_ID = "extra_rule_id"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_REASON = "extra_reason"
        const val EXTRA_MINDFUL_PAUSE = "extra_mindful_pause"
        const val EXTRA_LAUNCH_PROMPT = "extra_launch_prompt"
        const val EXTRA_SHARED_CHOOSER = "extra_shared_chooser"
        const val EXTRA_SELF_TEST = "extra_self_test"
        const val EXTRA_REMAINING_MINUTES = "extra_remaining_minutes"
        const val EXTRA_BUDGET_MINUTES = "extra_budget_minutes"
        const val EXTRA_SHARED_ZERO_BUDGET = "extra_shared_zero_budget"
    }
}

@Composable
private fun SelfTestScreen(onDone: () -> Unit) {
    LaunchedEffect(Unit) {
        delay(3_000L)
        onDone()
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("The lock works", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text("This screen covers a locked app. It closes by itself.", textAlign = TextAlign.Center)
            Button(onClick = onDone) { Text("Close") }
        }
    }
}

@Composable
private fun SegmentedOtpRow(
    code: String,
    onCodeChange: (String) -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { focusRequester.requestFocus() }
            .semantics { contentDescription = "6-digit TOTP code input" }
    ) {
        BasicTextField(
            value = code,
            onValueChange = onCodeChange,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester),
            decorationBox = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val boxCount = maxOf(6, code.length.coerceAtMost(8))
                    repeat(boxCount) { index ->
                        val ch = if (code.getOrNull(index) != null) "•" else ""
                        val focused = index == code.length.coerceAtMost(boxCount - 1)
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(
                                width = if (focused) 2.dp else 1.dp,
                                color = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = ch,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        )
    }
}
