package com.omnimonitor.app.core.update

import android.content.Context
import android.content.Intent
import androidx.work.WorkerParameters
import com.omnimonitor.app.MainActivity
import com.omnimonitor.app.core.monitoring.MonitorChannels

/** OmniMonitor's updater. Android asks the user before each install. */
object AppUpdater : ReleaseUpdater(
    UpdateConfig(
        appName = "OmniMonitor",
        apkName = "app-release.apk",
        prefsName = "omnimonitor_updates",
        receiver = AppUpdateReceiver::class.java,
        channel = MonitorChannels.UPDATES,
        notificationId = 4208,
        openApp = { context ->
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("navigate_to", "settings")
        },
        whereToFind = "Open Settings, App Updates"
    )
)

class AppUpdateReceiver : UpdateReceiver() {
    override val updater get() = AppUpdater
}

class AppUpdateWorker(appContext: Context, params: WorkerParameters) : UpdateWorker(appContext, params) {
    override val updater get() = AppUpdater
    override val schedule get() = Companion

    companion object : Schedule({ AppUpdater }, AppUpdateWorker::class.java, "daily_app_update")
}
