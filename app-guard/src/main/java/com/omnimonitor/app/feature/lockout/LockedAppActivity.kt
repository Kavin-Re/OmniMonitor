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
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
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
    private var isParentEntryState by mutableStateOf(false)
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
        isParentEntryState = intent?.getBooleanExtra(EXTRA_PARENT_ENTRY, false) ?: false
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
        // The launch dialog and the page of the tile lock nothing, so they do not take the other app away either.
        when {
            isParentEntryState -> finish()
            isLaunchPromptState -> continueToApp()
            else -> goHome()
        }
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
            BackHandler { if (isSelfTest || isParentEntryState) finish() else goHome() }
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
                if (isParentEntryState) {
                    ParentEntryScreen(onDone = ::finish, onOpenApp = ::openConsole)
                    return@OmniMonitorTheme
                }
                val scope = rememberCoroutineScope()
                var checking by remember { mutableStateOf(false) }
                var totpCode by remember { mutableStateOf("") }
                var useRecoveryText by remember { mutableStateOf(false) }
                var feedback by remember { mutableStateOf<String?>(null) }
                var showPassScanner by remember { mutableStateOf(false) }
                var askQrToken by remember { mutableStateOf<String?>(null) }
                var askMinutes by remember { mutableIntStateOf(15) }
                // The parent may leave with Home, the power button or for a call. The code must not wait for the next person.
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) { totpCode = "" }
                val offersParentMode = remember { ParentModeManager.isOffered(applicationContext) }
                var countdownSec by rememberSaveable(intentState) { mutableIntStateOf(if (isMindfulPause) 10 else 0) }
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
                        onNotNow = ::goHome,
                        onPlay = ::continueToApp,
                        breakAfterMin = intentState?.getIntExtra(EXTRA_BREAK_AFTER_MINUTES, 0) ?: 0,
                        breakMin = intentState?.getIntExtra(EXTRA_BREAK_MINUTES, 0) ?: 0,
                        parentEntry = { if (offersParentMode) ParentModeEntry(onStarted = ::continueToApp) }
                    )
                    return@OmniMonitorTheme
                }

                // Locks that come from no rule, such as protected settings pages, carry no rule id.
                val explained = intentState?.hasExtra(EXTRA_RULE_ID) == true && !isMindfulPause &&
                    (!isSharedChooser || sharedZeroBudget)
                var explanation by remember(intentState) { mutableStateOf<Pair<LockExplanation, String>?>(null) }
                var openAgain by remember(intentState) { mutableStateOf(false) }
                LaunchedEffect(intentState) {
                    while (explained) {
                        val nowUtc = TrustedTimeClock.now(context = applicationContext).trustedUtcMs
                        // Asked again only when the shown time has come. Another limit may have started meanwhile.
                        if (explanation == null || (explanation?.first?.untilUtc ?: Long.MAX_VALUE) <= nowUtc) {
                            val hadReason = explanation != null
                            explanation = withContext(Dispatchers.IO) {
                                LockExplanation.load(applicationContext, ruleId, nowUtc)?.let { it to it.opensAgain(nowUtc) }
                            }
                            if (explanation == null) {
                                openAgain = hadReason
                                break
                            }
                        }
                        delay(2_000L)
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
                            val running = dao.getActiveTimers().filter { it.ruleId == ruleId && it.expiresAtUtc > nowUtc }
                            // A pass does not open anything during a study sprint, so closing now would only start a loop.
                            running.any { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" } &&
                                running.none { it.timerType == "STUDY_SPRINT" }
                        }
                        if (activePass) {
                            withContext(Dispatchers.IO) {
                                GameLockoutCoordinator.currentlyLockedPackages = emptySet()
                                GameLockoutCoordinator.tickEnforcement(applicationContext)
                            }
                            finishUnlocked()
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
                            .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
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
                                openAgain -> "Ready"
                                isSharedChooser -> "Shared App"
                                isMindfulPause -> "Mindful Pause"
                                else -> "Saved for Later"
                            },
                            tone = when {
                                openAgain -> StatusTone.GOOD
                                isMindfulPause || isSharedChooser -> StatusTone.INFO
                                else -> StatusTone.WARNING
                            }
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = when {
                                openAgain -> "$appLabel is Ready Again"
                                isSharedChooser -> if (sharedZeroBudget) "$appLabel is Resting" else appLabel
                                isMindfulPause -> "Take a 10-Second Breath"
                                else -> "$appLabel is Resting"
                            },
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(6.dp))
                        // The explanation below says the same, but exactly and with the time.
                        if (explanation == null && !openAgain) {
                            Text(
                                text = when {
                                    !isMindfulPause -> reason
                                    countdownSec > 0 -> "Breathe in slowly… ${countdownSec}s, then you decide."
                                    else -> "Ready when you are."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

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
                                    "You can ask for more time or go Home."
                                } else {
                                    "You can ask a parent or go Home."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        Spacer(Modifier.height(22.dp))
                        GroupedSection {
                            if (openAgain) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    OutlinedButton(onClick = { goHome() }, modifier = Modifier.weight(1f)) { Text("Go Home") }
                                    Button(onClick = { openLockedApp() }, modifier = Modifier.weight(1f)) { Text("Open") }
                                }
                            } else if (isSharedChooser) {
                                SharedChooserContent(
                                    pkgName = pkgName,
                                    ruleId = ruleId,
                                    remainingMin = sharedRemainingMin,
                                    isResting = sharedZeroBudget,
                                    offersParentMode = offersParentMode,
                                    onDone = ::finish,
                                    onLeave = ::goHome,
                                    onScanPass = { showPassScanner = true }
                                )
                            } else if (isMindfulPause) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = { goHome() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Not Now")
                                    }
                                    OutlinedButton(
                                        enabled = countdownSec == 0,
                                        onClick = { finish() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(if (countdownSec > 0) "Open in ${countdownSec}s" else "Open")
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
                                            hasLocalPin -> "Parent: enter your PIN or code"
                                            isSoloUnpaired -> "Set a PIN in OmniGuard to unlock here"
                                            else -> "Enter the 6-digit code from the parent's phone"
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
                                        onValueChange = { totpCode = it.take(24) },
                                        label = { Text("Recovery Code (e.g. ABCD-1234)") },
                                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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
                                    Text(if (useRecoveryText) "Use PIN or code instead" else "Use a recovery code instead")
                                }

                                if (feedback != null) {
                                    Text(
                                        text = feedback!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        enabled = totpCode.isNotBlank() && !checking,
                                        onClick = {
                                            checking = true
                                            scope.launch {
                                                val outcome = withContext(Dispatchers.IO) {
                                                    unlockFor15Minutes(applicationContext, ruleId, totpCode, "runtime")
                                                }
                                                checking = false
                                                totpCode = ""
                                                if (outcome.authorized) finishUnlocked() else feedback = outcome.message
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
                                if (offersParentMode) {
                                    OutlinedButton(
                                        enabled = totpCode.isNotBlank() && !checking,
                                        onClick = {
                                            checking = true
                                            scope.launch {
                                                val outcome = withContext(Dispatchers.IO) {
                                                    ParentModeManager.unlock(applicationContext, totpCode)
                                                }
                                                checking = false
                                                totpCode = ""
                                                if (outcome.authorized) {
                                                    confirmParentMode(applicationContext)
                                                    finishUnlocked()
                                                } else {
                                                    feedback = outcome.message
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(PARENT_MODE_START_LABEL)
                                    }
                                    ParentModeHint()
                                }
                                if (offersParentMode &&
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
                                                            GameLockoutCoordinator.stopStudySprint(applicationContext)
                                                            GrantsLedger.startPass(applicationContext, pass)
                                                            GameLockoutCoordinator.releaseAllLocks(applicationContext)
                                                        }
                                                        finishUnlocked()
                                                    }
                                                },
                                                onError = { err -> feedback = err }
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Unlock 15m with Fingerprint")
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
                                                    feedback = "This phone is not paired yet. Ask your parent in person."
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
                                    finishUnlocked()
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

    private fun finishUnlocked() {
        val filter = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.state.value
        BlockedPage.reopenIntent(pkgNameState, namesAreFiltered = filter.isActive && filter.dnsSinkholeMode)
            ?.let { runCatching { startActivity(it) } }
        finish()
    }

    /** Closing this screen is enough when the app is still below it. Android may have closed it, though. */
    private fun openLockedApp() {
        packageManager.getLaunchIntentForPackage(pkgNameState)?.let { runCatching { startActivity(it) } }
        finish()
    }

    private fun openConsole() {
        startActivity(
            Intent(this, com.omniguard.app.GuardMainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("navigate_to", "lockout")
        )
        finish()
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

        /** Opened by the Quick Settings tile: starts or ends Parent Mode without waiting for a lock. */
        fun parentEntryIntent(context: Context): Intent = Intent(context, LockedAppActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_PARENT_ENTRY, true)
        }

        private fun guardSurface(intent: Intent?): GuardSurface? =
            intent?.getStringExtra(EXTRA_GUARD_SURFACE)?.let { name -> GuardSurface.entries.firstOrNull { it.name == name } }

        const val EXTRA_RULE_ID = "extra_rule_id"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_REASON = "extra_reason"
        const val EXTRA_MINDFUL_PAUSE = "extra_mindful_pause"
        const val EXTRA_LAUNCH_PROMPT = "extra_launch_prompt"
        const val EXTRA_SHARED_CHOOSER = "extra_shared_chooser"
        const val EXTRA_PARENT_ENTRY = "extra_parent_entry"
        const val EXTRA_BREAK_AFTER_MINUTES = "extra_break_after_minutes"
        const val EXTRA_BREAK_MINUTES = "extra_break_minutes"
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
                ) {
        BasicTextField(
            value = code,
            onValueChange = onCodeChange,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .semantics {
                    contentDescription = "PIN or code"
                    password()
                },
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
