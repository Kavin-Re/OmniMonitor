package com.omnimonitor.app.core.monitoring

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundNotification()
        startLoop()
        _isRunning.value = true
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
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
