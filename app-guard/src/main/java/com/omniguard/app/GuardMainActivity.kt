package com.omniguard.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.feature.lockout.ChildModePolicy
import com.omnimonitor.app.feature.lockout.ChildMySpaceScreen
import com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer
import com.omnimonitor.app.feature.lockout.LockoutRoute
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import com.omnimonitor.app.feature.lockout.QrFamilyOutcome
import com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class GuardMainActivity : ComponentActivity() {
    private var deepLinkStatus by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        startGuardService()
        handleIncomingIntent(intent)

        val prefs = DataPlanPreferences(applicationContext)
        setContent {
            val settings by prefs.settings.collectAsState(initial = DataPlanSettings())
            val scope = rememberCoroutineScope()
            var isChildRestricted by remember {
                mutableStateOf(
                    ChildModePolicy.isChildRestricted(
                        ParentCommandEngine.getRole(this),
                        DeviceOwnerEnforcer.isDeviceOwner(this)
                    )
                )
            }
            OmniMonitorTheme(
                themeMode = settings.themeMode,
                useDynamicColor = settings.useDynamicColor
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                ) {
                    if (isChildRestricted) {
                        ChildMySpaceScreen(
                            settings = settings,
                            onSelectThemeMode = { mode ->
                                scope.launch(Dispatchers.IO) { prefs.setThemeMode(mode) }
                            },
                            onToggleDynamicColor = { enabled ->
                                scope.launch(Dispatchers.IO) { prefs.setUseDynamicColor(enabled) }
                            },
                            onParentUnlocked = { isChildRestricted = false }
                        )
                    } else {
                        LockoutRoute(
                            usageAccessGranted = PermissionChecker.hasUsageStatsPermission(this@GuardMainActivity)
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun startGuardService() {
        val svc = Intent(this, GuardMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { startForegroundService(svc) }
        } else {
            runCatching { startService(svc) }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "omnimonitor" && uri.host == "sync") {
            val token = uri.getQueryParameter("t") ?: return
            val db = AppDatabase.getInstance(applicationContext)
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                val outcome = QrPairingAndCommandHandler.handleScannedPayload(applicationContext, db.lockDao(), token, nowUtc)
                deepLinkStatus = when (outcome) {
                    is QrFamilyOutcome.Paired -> outcome.message
                    is QrFamilyOutcome.CommandApplied -> outcome.message
                    is QrFamilyOutcome.ChildRequestReceived -> "Request received: +${outcome.request.requestedMinutes}m"
                    is QrFamilyOutcome.Rejected -> outcome.reason
                }
            }
        }
    }
}
