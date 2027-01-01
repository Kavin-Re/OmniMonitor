package com.omniguard.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.feature.lockout.ChildHomeScreen
import com.omnimonitor.app.feature.lockout.ChildModePolicy
import com.omnimonitor.app.feature.lockout.ChildMySpaceScreen
import com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer
import com.omnimonitor.app.feature.lockout.FirstRunSetupScreen
import com.omnimonitor.app.feature.lockout.GuardBackup
import com.omnimonitor.app.feature.lockout.LockoutRoute
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import com.omnimonitor.app.feature.lockout.QrFamilyOutcome
import com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler
import com.omnimonitor.app.feature.lockout.SharedAppSessionManager
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import com.omnimonitor.app.feature.lockout.OwnerAuth
import com.omnimonitor.app.feature.lockout.OwnerSession
import com.omnimonitor.app.feature.lockout.OwnerWindow
import com.omnimonitor.app.feature.lockout.SelfProtection
import com.omnimonitor.app.feature.lockout.WebFilterWatch
import com.omnimonitor.app.feature.lockout.rememberOwnerSessionSeconds
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GuardMainActivity : ComponentActivity() {
    private var deepLinkStatus by mutableStateOf<String?>(null)
    private var initialTabIndexState by mutableIntStateOf(0)
    private var openUsageState by mutableStateOf(false)
    private var navigationRequestState by mutableIntStateOf(0)
    private val vpnRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        OwnerSession.onPickerResult()
        if (it.resultCode == RESULT_OK) WebFilterWatch.start(this)
    }

    /** Turning protection on needs no PIN, also on a child's phone. */
    private fun turnWebFilterOnAgain() {
        val question = WebFilterWatch.turnOnAgain(this) ?: return
        OwnerSession.keepThroughPicker()
        runCatching { vpnRequest.launch(question) }.onFailure { OwnerSession.onPickerResult() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        intent = withoutForeignExtras(intent)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        startGuardService()
        // On a rotation the same intent comes back, and its link was already handled.
        if (savedInstanceState == null) handleIncomingIntent(intent)

        val prefs = DataPlanPreferences(applicationContext)
        setContent {
            val settings by prefs.settings.collectAsState(initial = DataPlanSettings())
            val scope = rememberCoroutineScope()
            val ownerSessionSeconds by rememberOwnerSessionSeconds()
            val ownerUnlocked = ownerSessionSeconds > 0L
            var policyRestricted by remember { mutableStateOf(readPolicyRestricted()) }
            // The role can change during a session, so read it again when the session ends.
            LaunchedEffect(ownerUnlocked) { policyRestricted = readPolicyRestricted() }
            val isChildRestricted = policyRestricted && !ownerUnlocked
            OmniMonitorTheme(
                themeMode = settings.themeMode,
                useDynamicColor = settings.useDynamicColor
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                ) {
                    var usageAccessGranted by remember {
                        mutableStateOf(PermissionChecker.hasUsageStatsPermission(this@GuardMainActivity))
                    }
                    var resumes by remember { mutableIntStateOf(0) }
                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val obs = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                usageAccessGranted = PermissionChecker.hasUsageStatsPermission(this@GuardMainActivity)
                                policyRestricted = readPolicyRestricted()
                                resumes++
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(obs)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
                    }
                    var showSharedSetup by rememberSaveable {
                        mutableStateOf(
                            !isChildRestricted && (
                                GuardBackup.isWaitingForPin(this@GuardMainActivity) ||
                                    !SharedAppSessionManager.isSharedModeActive(this@GuardMainActivity) &&
                                    !ParentCommandEngine.hasLocalParentPin(this@GuardMainActivity)
                                )
                        )
                    }
                    // The widget and the wrap-up lead to the usage view, not to a setup that was never finished.
                    LaunchedEffect(navigationRequestState) {
                        if (openUsageState && !GuardBackup.isWaitingForPin(this@GuardMainActivity)) showSharedSetup = false
                    }
                    // Null until it is known. Nothing is shown meanwhile, so the console never flashes in front of a child.
                    var hasCredential by remember {
                        mutableStateOf(true.takeIf { ParentCommandEngine.hasLocalParentPin(this@GuardMainActivity) })
                    }
                    LaunchedEffect(ownerUnlocked, resumes) {
                        hasCredential = withContext(Dispatchers.IO) {
                            OwnerAuth.isCredentialConfigured(
                                applicationContext, AppDatabase.getInstance(applicationContext).lockDao()
                            )
                        }
                    }
                    val waitsForPin = showSharedSetup && GuardBackup.isWaitingForPin(this@GuardMainActivity)
                    val showsChildHome = BuildConfig.SHARED_PHONE_ONLY && !ownerUnlocked && !waitsForPin
                    Column(modifier = Modifier.fillMaxSize()) {
                        deepLinkStatus?.let { msg ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { deepLinkStatus = null }) { Text("Dismiss") }
                                }
                            }
                        }
                        if (isChildRestricted) {
                        ChildMySpaceScreen(
                            settings = settings,
                            onSelectThemeMode = { mode ->
                                scope.launch(Dispatchers.IO) { prefs.setThemeMode(mode) }
                            },
                            onToggleDynamicColor = { enabled ->
                                scope.launch(Dispatchers.IO) { prefs.setUseDynamicColor(enabled) }
                            },
                            onParentUnlocked = { policyRestricted = readPolicyRestricted() },
                            openUsage = openUsageState,
                            navigationRequest = navigationRequestState
                        )
                    } else if (showsChildHome && hasCredential != false) {
                        // A code opens the session, and with it the console on the Overview or where a link pointed to.
                        if (hasCredential == true) {
                            // The first setup is over. What is left of it waits in the console.
                            LaunchedEffect(Unit) { showSharedSetup = false }
                            ChildHomeScreen(openUsage = openUsageState, navigationRequest = navigationRequestState)
                        }
                    } else if (showSharedSetup) {
                        FirstRunSetupScreen(
                            ownerUnlocked = ownerUnlocked,
                            // The Setup card on the Overview asks for the permissions, one after the other.
                            onFinished = { showSharedSetup = false },
                            onOpenConsole = { showSharedSetup = false }
                        )
                    } else {
                        LockoutRoute(
                            usageAccessGranted = usageAccessGranted,
                            initialTabIndex = initialTabIndexState,
                            // The child's page showed it already, and whoever unlocks wants the console.
                            openUsage = openUsageState && hasCredential != true,
                            navigationRequest = navigationRequestState
                        )
                    }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        val safe = withoutForeignExtras(intent)
        super.onNewIntent(safe)
        setIntent(safe)
        handleIncomingIntent(safe)
    }

    override fun onResume() {
        super.onResume()
        // Coming back means that the owner is done with the system pages.
        OwnerWindow.close()
        // Back from a settings page that the setup opened. From here on leaving the app locks it again.
        OwnerSession.onPickerResult()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        OwnerSession.onTouched()
    }

    override fun onStop() {
        super.onStop()
        OwnerSession.onHostStopped(isChangingConfigurations)
    }

    private fun readPolicyRestricted(): Boolean =
        !BuildConfig.SHARED_PHONE_ONLY && ChildModePolicy.isChildRestricted(
            ParentCommandEngine.getRole(this),
            DeviceOwnerEnforcer.isDeviceOwner(this)
        )

    private fun startGuardService() {
        val svc = Intent(this, GuardMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { startForegroundService(svc) }
        } else {
            runCatching { startService(svc) }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val target = intent?.getStringExtra(EXTRA_NAVIGATE_TO)?.lowercase()
        if (target != null) {
            navigationRequestState++
            openUsageState = target == ROUTE_USAGE
        }
        when (target) {
            "lockout", "overview", ROUTE_USAGE -> initialTabIndexState = 0
            WebFilterWatch.ROUTE -> {
                initialTabIndexState = 0
                turnWebFilterOnAgain()
            }
            "apps", "games" -> initialTabIndexState = 1
            "rules" -> initialTabIndexState = 2
            "guard" -> initialTabIndexState = 3
            "family" -> if (!com.omniguard.app.BuildConfig.SHARED_PHONE_ONLY) initialTabIndexState = 4
        }
        val uri = intent?.data ?: return
        val token = com.omnimonitor.app.feature.lockout.ShareLinkUtils.extractTokenFromUri(uri) ?: return
        run {
            val db = AppDatabase.getInstance(applicationContext)
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                val outcome = runCatching {
                    QrPairingAndCommandHandler.handleScannedPayload(
                        applicationContext, db.lockDao(), token, nowUtc,
                        // Any web page or app can open this link, so it never counts as the owner.
                        ownerAuthorized = false
                    )
                }.getOrElse { QrFamilyOutcome.Rejected("This link could not be read.") }
                deepLinkStatus = when (outcome) {
                    is QrFamilyOutcome.Paired -> outcome.message
                    is QrFamilyOutcome.CommandApplied -> outcome.message
                    is QrFamilyOutcome.Superseded -> outcome.message
                    is QrFamilyOutcome.ChildRequestReceived -> "Request received: +${outcome.request.requestedMinutes}m"
                    is QrFamilyOutcome.Rejected -> outcome.reason
                }
            }
        }
    }

    companion object {
        const val EXTRA_NAVIGATE_TO = "navigate_to"

        /**
         * Every app may open this screen. Reading any extra unpacks all of them, and one of a class that does not exist
         * here would crash the process that also holds the guard. So only what this screen knows is kept.
         */
        internal fun withoutForeignExtras(intent: Intent?): Intent {
            val target = runCatching { intent?.getStringExtra(EXTRA_NAVIGATE_TO) }.getOrNull()
            return Intent(intent?.action).setData(intent?.data).setFlags(intent?.flags ?: 0).apply {
                intent?.component?.let(::setComponent)
                intent?.categories?.forEach(::addCategory)
                target?.let { putExtra(EXTRA_NAVIGATE_TO, it) }
            }
        }

        const val ROUTE_USAGE = "usage"

        /** Opens "How Time Was Spent". */
        fun usageIntent(context: Context): Intent = Intent(context, GuardMainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_NAVIGATE_TO, ROUTE_USAGE)
    }
}
