package com.omniguard.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.feature.lockout.ChildModePolicy
import com.omnimonitor.app.feature.lockout.ChildMySpaceScreen
import com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.LockoutRoute
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import com.omnimonitor.app.feature.lockout.QrFamilyOutcome
import com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler
import com.omnimonitor.app.feature.lockout.SharedAppSessionManager
import com.omnimonitor.app.feature.lockout.SwitchRow
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import com.omnimonitor.app.feature.lockout.OwnerAuth
import com.omnimonitor.app.feature.lockout.OwnerSession
import com.omnimonitor.app.feature.lockout.OwnerSetupSecrets
import com.omnimonitor.app.feature.lockout.OwnerWindow
import com.omnimonitor.app.feature.lockout.SelfProtection
import com.omnimonitor.app.feature.lockout.rememberOwnerSessionSeconds
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GuardMainActivity : ComponentActivity() {
    private var deepLinkStatus by mutableStateOf<String?>(null)
    private var initialTabIndexState by mutableIntStateOf(0)
    private var openUsageState by mutableStateOf(false)
    private var navigationRequestState by mutableIntStateOf(0)
    private val deviceAdminRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        OwnerSession.onPickerResult()
    }

    private fun askForDeviceAdminIfProtected() {
        if (!SelfProtection.isEnabled(this) || SelfProtection.isAdminActive(this)) return
        OwnerSession.keepThroughPicker()
        runCatching { deviceAdminRequest.launch(SelfProtection.requestAdminIntent(this)) }
            .onFailure { OwnerSession.onPickerResult() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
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
                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val obs = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                usageAccessGranted = PermissionChecker.hasUsageStatsPermission(this@GuardMainActivity)
                                policyRestricted = readPolicyRestricted()
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(obs)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
                    }
                    var showSharedSetup by rememberSaveable {
                        mutableStateOf(
                            !isChildRestricted &&
                                !SharedAppSessionManager.isSharedModeActive(this@GuardMainActivity) &&
                                !ParentCommandEngine.hasLocalParentPin(this@GuardMainActivity)
                        )
                    }
                    // The widget and the wrap-up lead to the usage view, not to a setup that was never finished.
                    LaunchedEffect(navigationRequestState) { if (openUsageState) showSharedSetup = false }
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
                    } else if (showSharedSetup) {
                        var quickPin by remember { mutableStateOf("") }
                        var includeYoutube by remember { mutableStateOf(true) }
                        var includeSpotify by remember { mutableStateOf(true) }
                        var limitMins by remember { mutableIntStateOf(60) }
                        var protectItself by remember { mutableStateOf(true) }
                        var setupMsg by remember { mutableStateOf<String?>(null) }
                        val createdRecoveryCodes by OwnerSetupSecrets.recoveryCodes.collectAsState()
                        val hasRoot = remember { RootShellExecutor.hasSuBinary() }

                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .imePadding()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text("OmniGuard • Shared Phone Setup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(6.dp))
                            if (createdRecoveryCodes.isNotEmpty() && !ownerUnlocked) {
                                // The app was left with codes on screen. The console asks for the PIN before showing them.
                                LaunchedEffect(Unit) { showSharedSetup = false }
                            } else if (createdRecoveryCodes.isNotEmpty()) {
                                Text(
                                    "Save these emergency recovery codes (each can unlock once if PIN is forgotten):",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(12.dp))
                                GroupedSection(title = "Emergency Recovery Codes") {
                                    Text(
                                        createdRecoveryCodes.joinToString("  •  "),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                Spacer(Modifier.height(12.dp))
                                Button(
                                    onClick = {
                                        OwnerSetupSecrets.markRecoveryCodesSaved()
                                        showSharedSetup = false
                                        askForDeviceAdminIfProtected()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Saved — Open OmniGuard") }
                            } else {
                            Text(
                                "Set a Quick PIN so you can start uncounted Adult Sessions anytime, while keeping a calm daily budget for games and shared media.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(16.dp))
                            GroupedSection(title = "Shared Phone Defaults") {
                                OutlinedTextField(
                                    value = quickPin,
                                    onValueChange = { quickPin = it.filter(Char::isDigit).take(8) },
                                    label = { Text("4–8 Digit Quick PIN") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                SwitchRow(checked = includeYoutube, onCheckedChange = { includeYoutube = it }) {
                                    Text("Include YouTube (App + Browser)")
                                }
                                SwitchRow(checked = includeSpotify, onCheckedChange = { includeSpotify = it }) {
                                    Text("Include Spotify")
                                }
                                SwitchRow(checked = protectItself, onCheckedChange = { protectItself = it }) {
                                    Text("Ask for the PIN before OmniGuard can be removed")
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(30, 60, 90).forEach { m ->
                                        if (limitMins == m) {
                                            Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("${m}m") }
                                        } else {
                                            OutlinedButton(onClick = { limitMins = m }, modifier = Modifier.weight(1f)) { Text("${m}m") }
                                        }
                                    }
                                }
                                Button(
                                    onClick = {
                                        if (quickPin.length < 4) {
                                            setupMsg = "Enter at least 4 digits for Quick PIN."
                                            return@Button
                                        }
                                        scope.launch {
                                            val dao = AppDatabase.getInstance(this@GuardMainActivity).lockDao()
                                            // This screen also opens when an authenticator lock exists but no PIN does.
                                            val allowed = withContext(Dispatchers.IO) {
                                                OwnerAuth.isAuthorized(this@GuardMainActivity, dao)
                                            }
                                            if (!allowed) {
                                                setupMsg = "This phone already has a lock. Open the full console and unlock it there first."
                                                return@launch
                                            }
                                            withContext(Dispatchers.IO) {
                                                ParentCommandEngine.setLocalParentPin(this@GuardMainActivity, quickPin)
                                                GameLockoutCoordinator.activateSharedDeviceDefaults(
                                                    this@GuardMainActivity,
                                                    includeSpotify = includeSpotify,
                                                    includeYoutube = includeYoutube
                                                )
                                                dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)?.let { rule ->
                                                    dao.upsertRule(rule.copy(dailyBudgetMs = limitMins * 60_000L, updatedAtUtc = System.currentTimeMillis()))
                                                }
                                                if (hasRoot) {
                                                    val report = RootShellExecutor.bootstrapSharedPhonePermissions(this@GuardMainActivity)
                                                    withContext(Dispatchers.Main) {
                                                        Toast.makeText(this@GuardMainActivity, report, Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                                OwnerSession.open()
                                                OwnerSetupSecrets.ensureRecoveryCodes(dao)
                                                if (protectItself) {
                                                    SelfProtection.setEnabled(this@GuardMainActivity, true)
                                                    SelfProtection.reconcile(this@GuardMainActivity, dao)
                                                }
                                            }
                                            if (OwnerSetupSecrets.recoveryCodes.value.isEmpty()) {
                                                showSharedSetup = false
                                                askForDeviceAdminIfProtected()
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (hasRoot) "Enable Shared Phone + Root Guard" else "Enable Shared Phone Mode")
                                }
                                setupMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            }
                            Spacer(Modifier.height(8.dp))
                            TextButton(
                                onClick = { showSharedSetup = false },
                                modifier = Modifier.align(Alignment.End)
                            ) { Text("Open Full Guard Console") }
                            }
                        }
                    } else {
                        LockoutRoute(
                            usageAccessGranted = usageAccessGranted,
                            initialTabIndex = initialTabIndexState,
                            openUsage = openUsageState,
                            navigationRequest = navigationRequestState
                        )
                    }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Coming back means that the owner is done with the system pages.
        OwnerWindow.close()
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
                val outcome = QrPairingAndCommandHandler.handleScannedPayload(
                    applicationContext, db.lockDao(), token, nowUtc,
                    // Any web page or app can open this link, so it never counts as the owner.
                    ownerAuthorized = false
                )
                deepLinkStatus = when (outcome) {
                    is QrFamilyOutcome.Paired -> outcome.message
                    is QrFamilyOutcome.CommandApplied -> outcome.message
                    is QrFamilyOutcome.ChildRequestReceived -> "Request received: +${outcome.request.requestedMinutes}m"
                    is QrFamilyOutcome.Rejected -> outcome.reason
                }
            }
        }
    }

    companion object {
        const val EXTRA_NAVIGATE_TO = "navigate_to"
        const val ROUTE_USAGE = "usage"

        /** Opens "How Time Was Spent". */
        fun usageIntent(context: Context): Intent = Intent(context, GuardMainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_NAVIGATE_TO, ROUTE_USAGE)
    }
}
