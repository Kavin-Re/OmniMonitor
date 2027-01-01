package com.omnimonitor.app.core.monitoring

import android.app.NotificationManager
import com.omnimonitor.app.core.notifications.AlertChannel

/** OmniMonitor's own kinds of notifications. */
object MonitorChannels {
    val LIVE = AlertChannel("omnimonitor_live", "Live Telemetry Monitor", NotificationManager.IMPORTANCE_LOW)
    val OVERLAY = AlertChannel("omnimonitor_hud", "Floating Telemetry HUD", NotificationManager.IMPORTANCE_LOW)
    val UPDATES = AlertChannel("app_updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT)
}
