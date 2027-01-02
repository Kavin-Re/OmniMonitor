package com.omniguard.app

import com.omnimonitor.app.feature.lockout.GuardChannels
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.AccessibilityKeeper
import com.omnimonitor.app.feature.lockout.DailyWrapUpNotifier
import com.omnimonitor.app.feature.lockout.GameLaunchPromptManager
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GuardAccess
import com.omnimonitor.app.feature.lockout.LockdownWatch
import com.omnimonitor.app.feature.lockout.OtherSpaces
import com.omnimonitor.app.feature.lockout.OwnerSession
import com.omnimonitor.app.feature.lockout.OwnerWindow
import com.omnimonitor.app.feature.lockout.PackageChangeReceiver
import com.omnimonitor.app.feature.lockout.ParentModeManager
import com.omnimonitor.app.feature.lockout.SelfProtection
import com.omnimonitor.app.feature.lockout.SharedAppSessionManager
import com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService
import com.omnimonitor.app.feature.lockout.WifiP2pSyncManager
import com.omnimonitor.app.feature.lockout.WindDownReminder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class GuardMonitorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tickJob: Job? = null
    private var relayJob: Job? = null
    private var lockdownJob: Job? = null
    private val screenOn = kotlinx.coroutines.flow.MutableStateFlow(true)
    @Volatile
    private var wasAccessibilityEnabled = false
    private val packageChangeReceiver = PackageChangeReceiver()
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val keyguard = getSystemService(KeyguardManager::class.java)
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn.value = false
                    GameLockoutCoordinator.onScreenOff()
                    SharedAppSessionManager.onScreenOff(applicationContext)
                    ParentModeManager.onScreenOff(applicationContext, isKeyguardLocked = keyguard?.isKeyguardLocked == true)
                    GameLaunchPromptManager.onScreenOff()
                    OwnerWindow.close()
                    com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService.onScreenOff()
                    // Also while a file picker is open, which otherwise keeps the owner's session.
                    OwnerSession.clear()
                    serviceScope.launch {
                        runCatching { GameLockoutCoordinator.saveUsage(applicationContext) }
                        runCatching { com.omnimonitor.app.feature.lockout.ParentAuditTracker.flush(applicationContext) }
                    }
                }
                Intent.ACTION_USER_BACKGROUND ->
                    serviceScope.launch { runCatching { OtherSpaces.onOtherUserOpened(applicationContext) } }
                // A screensaver covers the phone without turning the screen off.
                Intent.ACTION_DREAMING_STARTED -> {
                    ParentModeManager.onScreenOff(
                        applicationContext, isKeyguardLocked = keyguard?.isKeyguardLocked == true, isDream = true
                    )
                }
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_DREAMING_STOPPED,
                Intent.ACTION_USER_PRESENT -> {
                    screenOn.value = getSystemService(PowerManager::class.java)?.isInteractive ?: true
                    ParentModeManager.onScreenBack(
                        applicationContext,
                        isKeyguardLocked = keyguard?.isKeyguardLocked == true,
                        // Without a screen lock Android sends this on every wake-up, and then only the time counts.
                        wasUnlocked = intent.action == Intent.ACTION_USER_PRESENT && keyguard?.isDeviceSecure == true
                    )
                    if (intent.action == Intent.ACTION_USER_PRESENT) {
                        com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService.onUnlocked()
                        LockdownWatch.onUnlocked(applicationContext)
                        serviceScope.launch { runCatching { OtherSpaces.check(applicationContext) } }
                    }
                    wake()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        screenOn.value = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        runCatching {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_USER_BACKGROUND)
                addAction(Intent.ACTION_DREAMING_STARTED)
                addAction(Intent.ACTION_DREAMING_STOPPED)
            }
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                screenFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        runCatching {
            val pkgFilter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
            ContextCompat.registerReceiver(
                this,
                packageChangeReceiver,
                pkgFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        val inForeground = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
            )
        }.isSuccess
        if (!inForeground) {
            // Android recreated the service in the background and does not let it stay.
            GuardServiceStarter.reportStopped(applicationContext)
            stopSelf()
            return
        }
        GuardServiceStarter.clearStoppedNotice(applicationContext)
        _isRunning.value = true
        com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.resumeIfEnabled(applicationContext)
        serviceScope.launch { runCatching { SelfProtection.reconcile(applicationContext) } }
        serviceScope.launch { runCatching { GameLockoutCoordinator.reconcileChangedPackages(applicationContext) } }
        serviceScope.launch { runCatching { OtherSpaces.check(applicationContext) } }
        watchAccess()
        startLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_END_ADULT_SESSION -> {
                serviceScope.launch {
                    SharedAppSessionManager.endAdultSession(applicationContext)
                    GameLockoutCoordinator.tickEnforcement(applicationContext)
                }
            }
            ACTION_END_PARENT_MODE -> {
                serviceScope.launch {
                    ParentModeManager.endNow(applicationContext)
                }
            }
            ACTION_FLUSH_P2P -> {
                serviceScope.launch { WifiP2pSyncManager.flushNow(applicationContext) }
                serviceScope.launch { GameLockoutCoordinator.tickEnforcement(applicationContext) }
            }
        }
        wake()
        return START_STICKY
    }

    /** False when Advanced Protection is the reason, which the parent can do nothing about on this page. */
    private fun reportForbiddenWatcher(): Boolean {
        if (!com.omnimonitor.app.feature.lockout.AdvancedProtection.blocksWatcher(applicationContext)) return true
        com.omnimonitor.app.core.notifications.OmniAlerts.post(
            context = applicationContext,
            tier = com.omnimonitor.app.core.notifications.NotificationTier.P1_ACTION_REQUIRED,
            dedupKey = "a11y_forbidden",
            title = "Websites are not watched any more",
            body = com.omnimonitor.app.feature.lockout.AdvancedProtection.WHY_WATCHER_IS_OFF,
            targetRoute = "lockout"
        )
        return false
    }

    /** Looks at the state itself, because what happened while this app was not running sent no event. */
    private fun noticeWhatWasTurnedOff() {
        val watcherLost = AccessibilityKeeper.noticeIfSwitchedOff(applicationContext)
        if (!GuardAccess.check(applicationContext) && !watcherLost) return
        serviceScope.launch {
            SelfProtection.reportTampering(
                applicationContext, "GUARD_ACCESS_REMOVED", "OmniGuard needs a parent",
                "One of its protections was turned off without the PIN. Tap to turn it on again.", ACCESS_NOTIF_ID
            )
        }
    }

    private val accessListener = AppOpsManager.OnOpChangedListener { _, packageName ->
        if (packageName == this.packageName) serviceScope.launch { runCatching { noticeWhatWasTurnedOff() } }
    }

    private fun watchAccess() {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return
        for (op in listOf(AppOpsManager.OPSTR_GET_USAGE_STATS, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW)) {
            runCatching { appOps.startWatchingMode(op, packageName, accessListener) }
        }
    }

    private fun startLoop() {
        if (tickJob?.isActive != true) {
            wasAccessibilityEnabled = com.omnimonitor.app.feature.lockout.UrlBarGamingWatcher.isWorking(applicationContext)
            tickJob = serviceScope.launch {
                while (isActive) {
                    val a11yNow = com.omnimonitor.app.feature.lockout.UrlBarGamingWatcher.isWorking(applicationContext)
                    runCatching { noticeWhatWasTurnedOff() }
                    val turnedOnAgain = AccessibilityKeeper.restoreIfStopped(applicationContext)
                    if (wasAccessibilityEnabled && !a11yNow && !turnedOnAgain && reportForbiddenWatcher() &&
                        (com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(applicationContext) ==
                            com.omnimonitor.app.feature.lockout.DeviceRole.CHILD_MANAGED ||
                            SelfProtection.mustBlock(applicationContext) ||
                            GameLockoutCoordinator.currentlyLockedPackages.isNotEmpty())
                    ) {
                        com.omnimonitor.app.core.notifications.OmniAlerts.post(
                            context = applicationContext,
                            tier = com.omnimonitor.app.core.notifications.NotificationTier.P1_ACTION_REQUIRED,
                            notificationId = 9421,
                            dedupKey = "a11y_revoked",
                            cooldownMs = 120_000L,
                            title = "OmniGuard Accessibility Guard stopped",
                            body = "Tap to re-enable browser & settings protection.",
                            targetRoute = "lockout"
                        )
                    }
                    wasAccessibilityEnabled = a11yNow
                    runCatching { if (LockdownWatch.isNeeded(applicationContext)) LockdownWatch.wake() }
                    runCatching { GameLockoutCoordinator.tickEnforcement(applicationContext) }
                    runCatching { WindDownReminder.check(applicationContext) }
                    runCatching { DailyWrapUpNotifier.check(applicationContext) }
                    val pauseMs = if (screenOn.value) {
                        GameLockoutCoordinator.nextTickDelayMs(applicationContext, UrlBarGamingWatcherService.instance != null)
                    } else 30_000L
                    if (pauseMs <= GameLockoutCoordinator.FAST_TICK_MS) {
                        delay(pauseMs)
                    } else {
                        withTimeoutOrNull(pauseMs) { wakeSignal.receive() }
                    }
                }
            }
        }
        if (lockdownJob?.isActive != true) {
            lockdownJob = serviceScope.launch { LockdownWatch.run(applicationContext, screenOn) }
        }
        if (relayJob?.isActive != true) {
            relayJob = serviceScope.launch {
                com.omnimonitor.app.feature.lockout.RelayLoop.of(applicationContext, screenOn).run()
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        GuardSyncWorker.enqueueImmediate(applicationContext)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { getSystemService(AppOpsManager::class.java)?.stopWatchingMode(accessListener) }
        runCatching { unregisterReceiver(packageChangeReceiver) }
        _isRunning.value = false
        tickJob?.cancel()
        relayJob?.cancel()
        lockdownJob?.cancel()
        serviceScope.cancel()
        // Nothing looks at the phone any more, so nothing else would turn the sensor off.
        com.omnimonitor.app.feature.lockout.IdlePauseDetector.reset()
        // Not in the service's own scope, which has just ended.
        val app = applicationContext
        CoroutineScope(Dispatchers.IO).launch { runCatching { GameLockoutCoordinator.saveUsage(app) } }
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, GuardMainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, GuardChannels.MONITOR.ensure(this))
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle("OmniGuard is on")
            .setContentText("Keeps track of play time")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        const val ACTION_FLUSH_P2P = "com.omniguard.app.ACTION_FLUSH_P2P"
        const val ACTION_END_ADULT_SESSION = "com.omniguard.app.ACTION_END_ADULT_SESSION"
        const val ACTION_END_PARENT_MODE = "com.omniguard.app.ACTION_END_PARENT_MODE"
        private const val NOTIF_ID = 4101
        private const val ACCESS_NOTIF_ID = 9425
        private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

        /** Ends the pause between two ticks early, for example because another app was opened. */
        fun wake() {
            wakeSignal.trySend(Unit)
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
