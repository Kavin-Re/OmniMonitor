package com.omnimonitor.app.core.monitoring

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.omnimonitor.app.core.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Visible-overlay-first 1Hz HUD: requires Settings.canDrawOverlays(context) == true.
 */
class FloatingHudService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var hudView: TextView? = null
    private var tickerJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) LiveMonitorControl.stopHud(this)
        if (intent?.action == ACTION_STOP || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm?.getNotificationChannel("omnimonitor_hud") == null) {
            nm?.createNotificationChannel(
                NotificationChannel("omnimonitor_hud", "Floating Telemetry HUD", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = NotificationCompat.Builder(this, "omnimonitor_hud")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle("OmniMonitor 1Hz HUD")
            .setContentText("Overlay active")
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                0,
                "Stop",
                PendingIntent.getService(
                    this,
                    2,
                    Intent(this, FloatingHudService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        if (!LiveMonitorControl.enterForeground(this, 4203, notif)) {
            stopSelf()
            return START_NOT_STICKY
        }
        _isRunning.value = true
        if (hudView == null) {
            attachOverlay()
        }
        return START_STICKY
    }

    private fun attachOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val tv = TextView(this).apply {
            setBackgroundColor(Color.argb(190, 18, 22, 30))
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(16, 8, 16, 8)
            contentDescription = "OmniMonitor speed and battery overlay"
            text = "Measuring…"
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Android 12 and later let touches through to the app below only up to this opacity.
            alpha = 0.8f
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 120
        }
        runCatching {
            wm.addView(tv, params)
            hudView = tv
            tickerJob = scope.launch {
                TelemetryHub.get(applicationContext).live.collect { sample ->
                    tv.text = "↓${FormatUtils.formatBytesPerSec(sample.network.rxBytesPerSec)} " +
                        "↑${FormatUtils.formatBytesPerSec(sample.network.txBytesPerSec)} • ${sample.battery.levelPercent}%"
                }
            }
        }
    }

    override fun onDestroy() {
        _isRunning.value = false
        tickerJob?.cancel()
        hudView?.let { v ->
            runCatching {
                (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.removeView(v)
            }
        }
        hudView = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.omnimonitor.app.HUD_STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
