package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.datastore.OmniThemeMode
import com.omnimonitor.app.core.qr.QrScannerDialog
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import com.omnimonitor.app.ui.theme.OmniMotion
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
    private var isIdleCheckState by mutableStateOf(false)
    private var isInFront by mutableStateOf(false)
    private var isCallPauseState by mutableStateOf(false)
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
        isIdleCheckState = intent?.getBooleanExtra(EXTRA_IDLE_CHECK, false) ?: false
        isCallPauseState = intent?.getBooleanExtra(EXTRA_CALL_PAUSE, false) ?: false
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
        isInFront = true
        BlockerLauncher.onLockScreenVisible(true)
        uncoverWhenDrawn()
        if (isSelfTest) LockSelfTest.onLockScreenShown()
        if (isLaunchPromptState) GameLaunchPromptManager.onPromptVisible(pkgNameState)
        // A lock screen in half of the display leaves the locked app usable in the other half.
        if (isInMultiWindowMode) leaveSplitScreen()
    }

    private val uncover = Runnable { BlockerLauncher.onLockScreenDrawn() }

    /** Android reports the end of the opening animation only when there was one. */
    private fun uncoverWhenDrawn() {
        val page = window.decorView
        page.removeCallbacks(uncover)
        runCatching {
            page.viewTreeObserver.registerFrameCommitCallback { page.postDelayed(uncover, ANIMATION_MS) }
            page.invalidate()
        }.onFailure { page.postDelayed(uncover, ANIMATION_MS) }
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        window.decorView.removeCallbacks(uncover)
        uncover.run()
    }

    override fun onPause() {
        window.decorView.removeCallbacks(uncover)
        BlockerLauncher.onLockScreenVisible(false)
        isInFront = false
        // The countdown stops with this page. Nobody may have "left" a game that is opened again behind it.
        if (isIdleCheckState) IdlePauseDetector.clearConfirmedIdle()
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
        if ((isIdleCheckState || isCallPauseState) && !isChangingConfigurations) finish()
    }

    private fun canShowCall(): Boolean =
        checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Back to the page of the phone app, in case ours opened on top of it. Calls of other apps stay in their notification. */
    private fun showCall() {
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runCatching { getSystemService(android.telecom.TelecomManager::class.java)?.showInCallScreen(false) }
        }
    }

    private fun leaveSplitScreen() {
        // The launch dialog and the page of the tile lock nothing, so they do not take the other app away either.
        when {
            isParentEntryState -> finish()
            isLaunchPromptState -> continueToApp()
            isIdleCheckState -> {
                IdlePauseDetector.snoozeAfterActiveConfirm(pkgNameState)
                finish()
            }
            isCallPauseState -> finish()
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
            val isNight = remember(intentState) {
                ScheduleAndBurstEngine.isWithinSchedule(
                    GameLockoutCoordinator.sleepSchedule, TrustedTimeClock.now(context = applicationContext).trustedUtcMs
                )
            }
            val prefs = remember { DataPlanPreferences(applicationContext) }
            val planSettings by prefs.settings.collectAsState(initial = DataPlanSettings())
            OmniMonitorTheme(
                // A bright page at night wakes up. The light theme waits until the morning here.
                themeMode = if (isNight && planSettings.themeMode != OmniThemeMode.AMOLED_DARK) OmniThemeMode.CHARCOAL_DARK
                else planSettings.themeMode,
                useDynamicColor = planSettings.useDynamicColor
            ) {
                if (isSelfTest) {
                    SelfTestScreen(onDone = ::finish)
                    return@OmniMonitorTheme
                }
                guardSurface(intentState)?.let { surface ->
                    OwnerPageScreen(
                        surface,
                        onAllowed = {
                            OwnerWindow.returnTo(this@LockedAppActivity, surface)
                            finish()
                        },
                        onLeave = ::goHome
                    )
                    return@OmniMonitorTheme
                }
                if (isParentEntryState) {
                    ParentEntryScreen(onDone = ::finish, onOpenApp = ::openConsole)
                    return@OmniMonitorTheme
                }
                if (isCallPauseState) {
                    CallPauseScreen(
                        onShowCall = ::showCall.takeIf { canShowCall() },
                        onCallFinished = ::finish,
                        onGoHome = ::goHome
                    )
                    return@OmniMonitorTheme
                }
                if (isIdleCheckState) {
                    IdleCheckScreen(
                        questionId = intentState?.getLongExtra(EXTRA_QUESTION_ID, 0L) ?: 0L,
                        isInFront = isInFront,
                        onStillPlaying = {
                            IdlePauseDetector.snoozeAfterActiveConfirm(pkgName)
                            finish()
                        },
                        onConfirmedIdle = {
                            if (isInFront) IdlePauseDetector.markConfirmedIdle(pkgName)
                        },
                        onResume = {
                            IdlePauseDetector.clearConfirmedIdle()
                            finish()
                        }
                    )
                    return@OmniMonitorTheme
                }
                val scope = rememberCoroutineScope()
                var feedback by remember { mutableStateOf<String?>(null) }
                var showPassScanner by remember { mutableStateOf(false) }
                val offersParentMode = remember { ParentModeManager.isOffered(applicationContext) }
                var countdownSec by rememberSaveable(intentState) { mutableIntStateOf(if (isMindfulPause) 10 else 0) }
                val sem = LocalOmniSemanticColors.current

                val context = LocalContext.current
                val appLabel = remember(pkgName) {
                    if (pkgName.startsWith("webgame:")) {
                        val domain = pkgName.removePrefix("webgame:")
                        if (SharedAppSessionManager.isSharedTarget(pkgName)) "YouTube ($domain)" else domain
                    } else {
                        runCatching {
                            context.packageManager.run { getApplicationLabel(getApplicationInfo(pkgName, 0)).toString() }
                        }.getOrDefault(pkgName)
                    }
                }
                // Not bound to the intent, because the same lock may be asked for again while a parent types.
                var doorOpen by remember(pkgName) { mutableStateOf(false) }

                LaunchedEffect(intentState) {
                    while (countdownSec > 0) {
                        delay(1_000L)
                        countdownSec--
                    }
                }

                val browseNormally: (() -> Unit)? = if (pkgName.startsWith("webgame:")) ::useBrowserNormally else null
                if (isLaunchPromptState) {
                    if (doorOpen) {
                        ParentDoorPage(
                            ParentDoorTarget(ruleId, pkgName, appLabel, setOf(ParentGrant.PARENT_MODE, ParentGrant.ADD_15)),
                            onBack = { doorOpen = false }, onGranted = { continueToApp() }
                        )
                        return@OmniMonitorTheme
                    }
                    LaunchPromptScreen(
                        appLabel = appLabel,
                        timeLeft = TimeLeft(sharedRemainingMin, launchBudgetMinState),
                        onNotNow = ::goHome,
                        onPlay = ::continueToApp,
                        breakAfterMin = intentState?.getIntExtra(EXTRA_BREAK_AFTER_MINUTES, 0) ?: 0,
                        breakMin = intentState?.getIntExtra(EXTRA_BREAK_MINUTES, 0) ?: 0,
                        onBrowseNormally = browseNormally,
                        onParent = { doorOpen = true }.takeIf { offersParentMode }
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
                            explanation = withContext(ScreenWork.dispatcher) {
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
                        val activePass = withContext(ScreenWork.dispatcher) {
                            val running = dao.getActiveTimers().filter { it.ruleId == ruleId && it.expiresAtUtc > nowUtc }
                            // A pass does not open anything during a study sprint, so closing now would only start a loop.
                            running.any { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" } &&
                                running.none { it.timerType == "STUDY_SPRINT" }
                        }
                        if (activePass) {
                            withContext(ScreenWork.dispatcher) {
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

                val extraTimeBlockedBy = explanation?.first?.takeIf { !it.opensWithExtraTime }
                    ?.let { "Would not open it now: ${it.cause}. A Quick Pass does." }
                if (doorOpen) {
                    val hasNoPin = remember {
                        !ParentCommandEngine.hasLocalParentPin(applicationContext) &&
                            ParentCommandEngine.getRole(applicationContext) == DeviceRole.STANDALONE &&
                            ParentCommandEngine.getPairedSecretBase32(applicationContext) == null
                    }
                    val isResting = !isSharedChooser || sharedZeroBudget
                    ParentDoorPage(
                        target = ParentDoorTarget(
                            ruleId = ruleId,
                            packageName = pkgName,
                            appLabel = if (SharedAppSessionManager.isSharedTarget(pkgName)) appLabel.substringBefore(" (") else appLabel,
                            grants = setOfNotNull(
                                ParentGrant.PARENT_MODE.takeIf { offersParentMode }, ParentGrant.THIS_APP.takeIf { isSharedChooser },
                                ParentGrant.ADD_15, ParentGrant.PASS_15.takeIf { isResting }
                            ),
                            extraTimeBlockedBy = extraTimeBlockedBy
                        ),
                        onBack = { doorOpen = false },
                        hint = "No PIN is set on this phone yet. Set one in OmniGuard first.".takeIf { hasNoPin },
                        askFingerprint = if (offersParentMode && !isSharedChooser &&
                            !ParentModeManager.isChildSharesFingerprint(applicationContext) &&
                            com.omnimonitor.app.core.security.AppLockGuard.canAuthenticateStrong(applicationContext)
                        ) { onConfirmed, onError ->
                            com.omnimonitor.app.core.security.AppLockGuard.promptBiometricOwnerOnly(
                                activity = this@LockedAppActivity, onUnlocked = onConfirmed, onError = onError
                            )
                        } else null,
                        onGranted = { grant ->
                            if (isSharedChooser) {
                                // Time for the child: the child's visit starts at once, without asking how long.
                                if (grant != ParentGrant.PARENT_MODE && grant != ParentGrant.THIS_APP) {
                                    SharedAppSessionManager.startChildCountedSession(pkgName)
                                }
                                finish()
                            } else finishUnlocked()
                        }
                    )
                    return@OmniMonitorTheme
                }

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
                        // No picture of the app: it is made to start the app, which is not what this page is for.
                        if (isMindfulPause) {
                            Box(Modifier.size(110.dp).scale(breathScale).clip(CircleShape).background(sem.infoContainer))
                            Spacer(Modifier.height(16.dp))
                        } else if (explained && !openAgain) {
                            Icon(
                                Icons.Outlined.Bedtime, contentDescription = null, tint = sem.info,
                                modifier = Modifier.size(72.dp).clip(CircleShape).background(sem.infoContainer).padding(20.dp)
                            )
                            Spacer(Modifier.height(16.dp))
                        }
                        StatusPill(
                            text = when {
                                openAgain -> "Ready"
                                isSharedChooser && !sharedZeroBudget -> "Before You Start"
                                isMindfulPause -> "Mindful Pause"
                                else -> "See You Later"
                            },
                            tone = when {
                                openAgain -> StatusTone.GOOD
                                else -> StatusTone.INFO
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
                                    isSharedChooser && !sharedZeroBudget && sharedRemainingMin > 0 ->
                                        if (sharedRemainingMin == 1) "1 minute left today" else "$sharedRemainingMin minutes left today"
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
                            StatusPill(text = "${left.short} left ${left.ofLimit}", tone = StatusTone.INFO)
                        }

                        explanation?.let { (lock, opensAgain) ->
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = listOfNotNull(
                                    // Only a rule with a name of its own says more than the sentence below.
                                    "Rule: ${lock.ruleName}".takeIf { ruleId != GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID },
                                    "${lock.cause}. $opensAgain"
                                ).joinToString("\n"),
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "A good time for something else.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        Spacer(Modifier.height(22.dp))
                        GroupedSection(modifier = Modifier.widthIn(max = 480.dp)) {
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
                                    appLabel = appLabel,
                                    remainingMin = sharedRemainingMin,
                                    isResting = sharedZeroBudget,
                                    onOpen = ::finish,
                                    onLeave = ::goHome,
                                    onScanPass = { showPassScanner = true },
                                    scanProblem = feedback,
                                    onBrowseNormally = browseNormally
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
                                browseNormally?.let { UseBrowserNormallyButton(it, isMain = false) }
                            } else {
                                browseNormally?.let { UseBrowserNormallyButton(it, isMain = true) }
                                if (browseNormally == null) {
                                    Button(onClick = ::goHome, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
                                } else {
                                    OutlinedButton(onClick = ::goHome, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
                                }
                                AskForTime(appLabel, scanProblem = feedback, onScanPass = { showPassScanner = true })
                            }
                        }
                        if (!openAgain && !isMindfulPause) ParentLink({ doorOpen = true }, Modifier.padding(top = 16.dp))
                    }
                }
                if (showPassScanner) {
                    QrScannerDialog(
                        title = "Scan the Parent's QR Code",
                        hint = "On the parent's phone, open OmniGuard and choose how much time to give. Then scan the code it shows.",
                        onScanned = { raw ->
                            scope.launch {
                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                val outcome = withContext(ScreenWork.dispatcher) {
                                    QrPairingAndCommandHandler.handleScannedPayload(
                                        applicationContext, dao, raw, TrustedTimeClock.now().trustedUtcMs, ownerAuthorized = false
                                    )
                                }
                                if (outcome is QrFamilyOutcome.CommandApplied) {
                                    withContext(ScreenWork.dispatcher) {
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

    /** Only the page is limited, not the browser. The page stays limited and asks again when it comes back. */
    private fun useBrowserNormally() {
        val browser = BlockedPage.browserOf(pkgNameState)
        browser?.let { UrlBarGamingWatcher.onPageLeft(it) }
        if (isLaunchPromptState) GameLaunchPromptManager.markDeclined(pkgNameState)
        val opened = listOf(browser, null).distinct().any { target ->
            runCatching { startActivity(BlockedPage.normalTabIntent(target)) }.isSuccess
        }
        if (opened) finish() else goHome()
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

        fun idleCheckIntent(context: Context, packageName: String): Intent = Intent(context, LockedAppActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_IDLE_CHECK, true)
            putExtra(EXTRA_QUESTION_ID, android.os.SystemClock.elapsedRealtimeNanos())
            putExtra(EXTRA_PACKAGE_NAME, packageName)
        }

        fun callPauseIntent(context: Context, packageName: String): Intent = Intent(context, LockedAppActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_CALL_PAUSE, true)
            putExtra(EXTRA_PACKAGE_NAME, packageName)
        }

        private fun guardSurface(intent: Intent?): GuardSurface? =
            intent?.getStringExtra(EXTRA_GUARD_SURFACE)?.let { name -> GuardSurface.entries.firstOrNull { it.name == name } }

        const val EXTRA_RULE_ID = "extra_rule_id"
        private const val ANIMATION_MS = 400L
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
        const val EXTRA_IDLE_CHECK = "extra_idle_check"
        private const val EXTRA_QUESTION_ID = "extra_question_id"
        const val EXTRA_CALL_PAUSE = "extra_call_pause"
    }
}

@Composable
private fun CallPauseScreen(
    onCallFinished: () -> Unit,
    onGoHome: () -> Unit,
    onShowCall: (() -> Unit)?
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) {
            delay(400L)
            if (!GameLockoutCoordinator.isCallRinging(context)) {
                onCallFinished()
                break
            }
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Incoming Call — Game Paused",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            Text(
                "Answer or decline the call to continue. Your game timer is paused.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            onShowCall?.let { Button(onClick = it) { Text("Show Call") } }
            OutlinedButton(onClick = onGoHome) {
                Text("Go to Home Screen")
            }
        }
    }
}

@Composable
private fun IdleCheckScreen(
    questionId: Long,
    isInFront: Boolean,
    onStillPlaying: () -> Unit,
    onConfirmedIdle: () -> Unit,
    onResume: () -> Unit
) {
    // Each question starts new. A rotation does not.
    var secondsLeft by rememberSaveable(questionId) { mutableIntStateOf(10) }
    val paused = secondsLeft <= 0

    LaunchedEffect(questionId, isInFront) {
        if (!isInFront) return@LaunchedEffect
        while (secondsLeft > 0) {
            delay(1_000L)
            secondsLeft--
        }
        onConfirmedIdle()
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!paused) {
                Text(
                    "Still playing?",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Text(
                    "No touch or movement was detected for 2 minutes. Pausing your game timer in ${secondsLeft}s.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Button(onClick = onStillPlaying, modifier = Modifier.fillMaxWidth()) {
                    Text("Yes, I'm still playing")
                }
            } else {
                Text(
                    "Game Paused — Left Untouched",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Text(
                    "Your daily timer is paused so no minutes are wasted while you're away.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Button(onClick = onResume, modifier = Modifier.fillMaxWidth()) {
                    Text("Resume Game")
                }
            }
        }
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
