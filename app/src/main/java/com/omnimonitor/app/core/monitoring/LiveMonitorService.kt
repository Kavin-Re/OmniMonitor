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
import com.omnimonitor.app.core.resilience.SelfCrashGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectIndexed
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import java.util.Locale

class LiveMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LiveMonitorControl.stop(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundNotification()) {
            stopSelf()
            return START_NOT_STICKY
        }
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

    private fun startForegroundNotification(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Live Telemetry Monitor", NotificationManager.IMPORTANCE_LOW)
        )
        return LiveMonitorControl.enterForeground(this, NOTIF_ID, buildNotification("Starting live telemetry..."))
    }

    private fun startLoop() {
        if (monitorJob?.isActive == true) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (SelfCrashGuard.safeModeActive) {
            nm.notify(NOTIF_ID, buildNotification("Paused by Safe Mode. Open Settings to leave it."))
            return
        }
        monitorJob = scope.launch {
            // Listening keeps the hub sampling and recording while no screen is open.
            TelemetryHub.get(applicationContext).live
                .filter { ScreenState.isOn(applicationContext).value }
                .collectIndexed { i, sample -> if (i % 3 == 0) nm.notify(NOTIF_ID, buildNotification(summaryOf(sample))) }
        }
    }

    private fun summaryOf(sample: LiveSample) = String.format(
        Locale.US,
        "↓ %s  ↑ %s • %d%% (%.1fW)",
        FormatUtils.formatBytesPerSec(sample.network.rxBytesPerSec),
        FormatUtils.formatBytesPerSec(sample.network.txBytesPerSec),
        sample.battery.levelPercent,
        sample.battery.powerWatts
    )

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
            .addAction(
                0,
                "Stop",
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, LiveMonitorService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    companion object {
        const val ACTION_STOP = "com.omnimonitor.app.LIVE_STOP"
        private const val CHANNEL_ID = "omnimonitor_live"
        private const val NOTIF_ID = 4201

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
