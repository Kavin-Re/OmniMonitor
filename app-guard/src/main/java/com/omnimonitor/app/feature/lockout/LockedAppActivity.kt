package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.datastore.OmniThemeMode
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
                    OwnerPageScreen(surface, onAllowed = ::finish, onLeave = ::goHome)
                    return@OmniMonitorTheme
                }
                if (isParentEntryState) {
                    ParentEntryScreen(onDone = ::finish, onOpenApp = ::openConsole)
                    return@OmniMonitorTheme
                }
                val scope = rememberCoroutineScope()
                var feedback by remember { mutableStateOf<String?>(null) }
                var showPassScanner by remember { mutableStateOf(false) }
                var askQrToken by remember { mutableStateOf<String?>(null) }
                var askMinutes by remember { mutableIntStateOf(15) }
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

                val browseNormally: (() -> Unit)? = if (pkgName.startsWith("webgame:")) ::useBrowserNormally else null
                if (isLaunchPromptState) {
                    LaunchPromptScreen(
                        appLabel = appLabel,
                        appIcon = appIconBitmap,
                        timeLeft = TimeLeft(sharedRemainingMin, launchBudgetMinState),
                        onNotNow = ::goHome,
                        onPlay = ::continueToApp,
                        breakAfterMin = intentState?.getIntExtra(EXTRA_BREAK_AFTER_MINUTES, 0) ?: 0,
                        breakMin = intentState?.getIntExtra(EXTRA_BREAK_MINUTES, 0) ?: 0,
                        onBrowseNormally = browseNormally,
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
                                    sem.infoContainer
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
                                text = if (ParentCommandEngine.getPairedSecretBase32(applicationContext) != null) {
                                    "Your progress is fine. You can ask for more time."
                                } else {
                                    "You can ask a parent for more time."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        val extraTimeBlockedBy = explanation?.first?.takeIf { !it.opensWithExtraTime }
                            ?.let { "Extra minutes alone would not open it now: ${it.cause}." }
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
                                    ruleId = ruleId,
                                    remainingMin = sharedRemainingMin,
                                    isResting = sharedZeroBudget,
                                    offersParentMode = offersParentMode,
                                    onDone = ::finish,
                                    onLeave = ::goHome,
                                    onScanPass = { showPassScanner = true },
                                    onBrowseNormally = browseNormally,
                                    extraTimeBlockedBy = extraTimeBlockedBy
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
                                            Text("Scan QR Code")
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
                                            Text("Ask for +${askMinutes}m")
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
                                        label = "The parent's phone scans this to approve",
                                        sizeDp = 150.dp
                                    )
                                }
                                feedback?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if (!openAgain && !isSharedChooser && !isMindfulPause) {
                            Spacer(Modifier.height(12.dp))
                            GroupedSection(modifier = Modifier.widthIn(max = 480.dp)) {
                                val hasLocalPin = remember { ParentCommandEngine.hasLocalParentPin(applicationContext) }
                                val isSoloUnpaired = remember {
                                    ParentCommandEngine.getRole(applicationContext) == DeviceRole.STANDALONE &&
                                        ParentCommandEngine.getPairedSecretBase32(applicationContext) == null
                                }
                                ParentPanel(
                                    target = ParentPanelTarget(
                                        ruleId = ruleId,
                                        packageName = pkgName,
                                        grants = listOfNotNull(
                                            ParentGrant.ADD_15, ParentGrant.ADD_30, ParentGrant.PASS_15,
                                            ParentGrant.PARENT_MODE.takeIf { offersParentMode }
                                        ),
                                        extraTimeBlockedBy = extraTimeBlockedBy
                                    ),
                                    startOpen = true,
                                    codeLabel = if (hasLocalPin || isSoloUnpaired) "PIN or 6-digit code" else "6-digit code from the parent's phone",
                                    hint = "No PIN is set on this phone yet. Set one in OmniGuard first.".takeIf { !hasLocalPin && isSoloUnpaired },
                                    askFingerprint = if (offersParentMode &&
                                        !ParentModeManager.isChildSharesFingerprint(applicationContext) &&
                                        com.omnimonitor.app.core.security.AppLockGuard.canAuthenticateStrong(applicationContext)
                                    ) { onConfirmed, onError ->
                                        com.omnimonitor.app.core.security.AppLockGuard.promptBiometricOwnerOnly(
                                            activity = this@LockedAppActivity, onUnlocked = onConfirmed, onError = onError
                                        )
                                    } else null,
                                    onGranted = { finishUnlocked() }
                                )
                            }
                        }
                    }
                }
                if (showPassScanner) {
                    QrScannerDialog(
                        title = "Scan the Parent's QR Code",
                        hint = "On the parent's phone, open OmniGuard and choose how much time to give. Then scan the code it shows.",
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
