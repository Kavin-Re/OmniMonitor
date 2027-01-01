package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import com.omnimonitor.app.core.notifications.AlertChannel

/** OmniGuard's own kinds of notifications. */
object GuardChannels {
    val MONITOR = AlertChannel("omniguard_monitor", "OmniGuard Focus Monitor", NotificationManager.IMPORTANCE_LOW)
    val SYNC = AlertChannel("omniguard_sync", "Family sync", NotificationManager.IMPORTANCE_LOW)
    val LIVE_TIMER = AlertChannel("omnimonitor_live_timer", "Focus Live Timer", NotificationManager.IMPORTANCE_LOW, badge = false)
    val REMINDERS = AlertChannel("omnimonitor_lockout_warnings", "Time reminders", NotificationManager.IMPORTANCE_DEFAULT)
    val WRAP_UP = AlertChannel("omniguard_daily_wrapup", "Daily Focus Wrap-Up", NotificationManager.IMPORTANCE_LOW)
    val UPDATES = AlertChannel("omniguard_updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT)

    /** Games hide the status bar, so only a notification that drops down is seen in time. It makes no sound. */
    val TIME_CUE = AlertChannel("omniguard_time_cues", "Time is almost up", NotificationManager.IMPORTANCE_HIGH, silent = true, badge = false)
}
