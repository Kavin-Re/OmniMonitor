package com.omnimonitor.app.core.monitoring

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.omnimonitor.app.MainActivity
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.telemetry.battery.BatteryTelemetry
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.radio.RadioTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class LiveMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var sseJob: Job? = null
    @Volatile private var activeSseConn: java.net.HttpURLConnection? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var p2pManager: com.omnimonitor.app.feature.lockout.WifiP2pSyncManager? = null
    private var bleManager: com.omnimonitor.app.feature.lockout.BleP2pSyncManager? = null
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                com.omnimonitor.app.feature.lockout.SharedAppSessionManager.onScreenOff(applicationContext)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END_ADULT_SESSION) {
            com.omnimonitor.app.feature.lockout.SharedAppSessionManager.endAdultSession(applicationContext)
            scope.launch {
                runCatching {
                    com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.tickEnforcement(applicationContext)
                }
            }
        }
        if (intent?.action == ACTION_STOP) {
            val isRestricted = com.omnimonitor.app.feature.lockout.ChildModePolicy.isChildRestricted(
                com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(applicationContext),
                com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer.isDeviceOwner(applicationContext)
            )
            if (!isRestricted) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        startForegroundNotification()
        startLoop()
        startSseLoop()
        _isRunning.value = true
        if (intent?.action == ACTION_FLUSH_P2P &&
            com.omnimonitor.app.feature.lockout.ParentCommandEngine.getPairedSecretBase32(applicationContext) != null
        ) {
            scope.launch {
                runCatching {
                    val mgr = p2pManager ?: com.omnimonitor.app.feature.lockout.WifiP2pSyncManager(applicationContext).also {
                        p2pManager = it
                    }
                    mgr.startSyncSession(onState = { _, _ -> })
                    val ble = bleManager ?: com.omnimonitor.app.feature.lockout.BleP2pSyncManager(applicationContext).also {
                        bleManager = it
                    }
                    ble.startSyncSession(lowLatency = true)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenOffReceiver) }
        networkCallback?.let { cb ->
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
        val sseToClose = activeSseConn
        activeSseConn = null
        if (sseToClose != null) {
            CoroutineScope(Dispatchers.IO).launch { runCatching { sseToClose.disconnect() } }
        }
        sseJob?.cancel()
        _isRunning.value = false
        p2pManager?.stopDiscovery()
        p2pManager = null
        bleManager?.stopSync()
        bleManager = null
        monitorJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Live Telemetry Monitor", NotificationManager.IMPORTANCE_LOW)
        )
        val fgsType = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        androidx.core.app.ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("Starting live telemetry..."), fgsType)
    }

    private fun startSseLoop() {
        if (sseJob?.isActive == true) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        if (cm != null && networkCallback == null) {
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    runCatching { activeSseConn?.disconnect() }
                }
            }
            networkCallback = cb
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }
        sseJob = scope.launch(Dispatchers.IO) {
            val backoffs = longArrayOf(5_000L, 15_000L, 60_000L, 300_000L)
            var failIdx = 0
            while (isActive) {
                if (!com.omnimonitor.app.feature.lockout.RemoteRelayClient.isEnabled(applicationContext) ||
                    com.omnimonitor.app.feature.lockout.ParentCommandEngine.getPairedSecretBase32(applicationContext) == null
                ) {
                    delay(15_000L)
                    continue
                }
                val conn = com.omnimonitor.app.feature.lockout.RemoteRelayClient.openSseStream(applicationContext)
                if (conn == null) {
                    delay(backoffs[failIdx.coerceAtMost(backoffs.lastIndex)])
                    if (failIdx < backoffs.lastIndex) failIdx++
                    continue
                }
                activeSseConn = conn
                try {
                    if (conn.responseCode in 200..299) {
                        failIdx = 0
                        val db = AppDatabase.getInstance(applicationContext)
                        val lockDao = db.lockDao()
                        conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            while (isActive) {
                                val line = reader.readLine() ?: break
                                if (!line.startsWith("data:")) continue
                                val json = line.removePrefix("data:").trim()
                                val tok = com.omnimonitor.app.feature.lockout.RemoteRelayClient
                                    .decryptSseDataLine(applicationContext, json) ?: continue
                                val nowUtc = com.omnimonitor.app.feature.lockout.TrustedTimeClock.now().trustedUtcMs
                                com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler
                                    .handleScannedPayload(applicationContext, lockDao, tok, nowUtc)
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { conn.disconnect() }
                    if (activeSseConn == conn) activeSseConn = null
                }
                delay(backoffs[failIdx.coerceAtMost(backoffs.lastIndex)])
                if (failIdx < backoffs.lastIndex) failIdx++
            }
        }
    }

    private fun startLoop() {
        if (monitorJob?.isActive == true) return
        val netTelemetry = NetworkTelemetry(applicationContext)
        val batteryTelemetry = BatteryTelemetry(applicationContext)
        val radioTelemetry = RadioTelemetry(applicationContext)
        val db = AppDatabase.getInstance(applicationContext)
        val prefs = DataPlanPreferences(applicationContext)
        val repo = TimelineRepository(applicationContext, db, prefs)
        val coordinator = MonitoringCoordinator(applicationContext, db, prefs, repo)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        monitorJob = scope.launch {
            var tickCount = 0
            var lastRelayPollMs = 0L
            while (isActive) {
                val safeMode = com.omnimonitor.app.core.resilience.SelfCrashGuard.safeModeActive
                val net = if (safeMode) null else netTelemetry.sampleSpeedOnly()
                val batt = if (safeMode) null else batteryTelemetry.sample()
                val summary = if (safeMode || net == null || batt == null) {
                    "Safe Mode active — Lockout Guard running"
                } else {
                    String.format(
                        Locale.US,
                        "↓ %s  ↑ %s • %d%% (%.1fW)",
                        FormatUtils.formatBytesPerSec(net.rxBytesPerSec),
                        FormatUtils.formatBytesPerSec(net.txBytesPerSec),
                        batt.levelPercent,
                        batt.powerWatts
                    )
                }
                if (tickCount % 3L == 0L) {
                    nm.notify(NOTIF_ID, buildNotification(summary))
                }

                if (!safeMode && net != null && batt != null && tickCount % 30 == 0) {
                    val radio = radioTelemetry.sample()
                    val hotspot = coordinator.sampleHotspotStateAndAccounting()
                    coordinator.syncHotspotSessionIfChanged(hotspot)
                    repo.recordBatterySample(
                        levelPercent = batt.levelPercent,
                        temperatureC = batt.temperatureCelsius,
                        voltageMv = batt.voltageMv,
                        currentMicroAmps = batt.currentMicroAmps,
                        statusLabel = batt.statusLabel,
                        isCharging = batt.statusLabel == "Charging" || batt.statusLabel == "Full"
                    )
                    repo.recordNetworkSample(
                        rxBytesPerSec = net.rxBytesPerSec,
                        txBytesPerSec = net.txBytesPerSec,
                        wifiBytes24h = net.wifiBytes24h,
                        mobileBytes24h = net.mobileBytes24h,
                        tetheringBytes24h = hotspot.tetheringBytes24h,
                        activeTransport = radio.activeTransport
                    )
                    coordinator.checkBatteryHealthAlert(batt.levelPercent, batt.statusLabel == "Charging")
                }
                runCatching {
                    com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.tickEnforcement(applicationContext)
                }
                if (!safeMode && tickCount % 60 == 0 &&
                    com.omnimonitor.app.feature.lockout.ParentCommandEngine.getPairedSecretBase32(applicationContext) != null
                ) {
                    runCatching {
                        val mgr = p2pManager ?: com.omnimonitor.app.feature.lockout.WifiP2pSyncManager(applicationContext).also {
                            p2pManager = it
                        }
                        mgr.startSyncSession(
                            onState = { _, _ -> },
                            onStatusUpdated = { msg ->
                                com.omnimonitor.app.core.notifications.OmniNotificationRouter.post(
                                    context = applicationContext,
                                    tier = com.omnimonitor.app.core.notifications.NotificationTier.P2_HEADS_UP,
                                    dedupKey = "p2p_sync_$msg",
                                    title = "Family Sync",
                                    body = msg,
                                    targetRoute = "lockout",
                                    actionLabel = "Open",
                                    cooldownMs = 10_000L
                                )
                            }
                        )
                        val ble = bleManager ?: com.omnimonitor.app.feature.lockout.BleP2pSyncManager(applicationContext).also {
                            bleManager = it
                        }
                        ble.startSyncSession(lowLatency = false)
                    }
                    val nowRelayMs = System.currentTimeMillis()
                    if (com.omnimonitor.app.feature.lockout.RemoteRelayClient.isEnabled(applicationContext) &&
                        nowRelayMs - lastRelayPollMs >= 30_000L
                    ) {
                        lastRelayPollMs = nowRelayMs
                        runCatching {
                            val tokens = com.omnimonitor.app.feature.lockout.RemoteRelayClient.pollTokens(applicationContext)
                            val lockDao = db.lockDao()
                            val nowUtc = com.omnimonitor.app.feature.lockout.TrustedTimeClock.now().trustedUtcMs
                            tokens.forEach { tok ->
                                when (val out = com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler.handleScannedPayload(applicationContext, lockDao, tok, nowUtc)) {
                                    is com.omnimonitor.app.feature.lockout.QrFamilyOutcome.CommandApplied ->
                                        com.omnimonitor.app.core.notifications.OmniNotificationRouter.post(
                                            context = applicationContext,
                                            tier = com.omnimonitor.app.core.notifications.NotificationTier.P2_HEADS_UP,
                                            dedupKey = "relay_${out.message}",
                                            title = "Family Sync",
                                            body = out.message,
                                            targetRoute = "lockout",
                                            cooldownMs = 10_000L
                                        )
                                    is com.omnimonitor.app.feature.lockout.QrFamilyOutcome.ChildRequestReceived -> {
                                        com.omnimonitor.app.feature.lockout.ParentCommandEngine.savePendingChildRequest(
                                            applicationContext,
                                            out.request
                                        )
                                        com.omnimonitor.app.core.notifications.OmniNotificationRouter.postTimeRequestWithActions(
                                            context = applicationContext,
                                            sequence = out.request.sequence,
                                            requestedMinutes = out.request.requestedMinutes,
                                            reason = out.request.reason
                                        )
                                    }
                                    else -> {}
                                }
                            }
                        }
                    }
                }
                tickCount++
                delay(1500L)
            }
        }
    }

    private fun buildNotification(content: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("OmniMonitor Live")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    companion object {
        const val ACTION_START = "com.omnimonitor.app.LIVE_START"
        const val ACTION_STOP = "com.omnimonitor.app.LIVE_STOP"
        const val ACTION_FLUSH_P2P = "com.omnimonitor.app.LIVE_FLUSH_P2P"
        const val ACTION_END_ADULT_SESSION = "com.omnimonitor.app.ACTION_END_ADULT_SESSION"
        private const val CHANNEL_ID = "omnimonitor_live"
        private const val NOTIF_ID = 4201

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
