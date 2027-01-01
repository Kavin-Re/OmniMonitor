package com.omnimonitor.sentinel

import android.content.Context
import android.content.Intent
import androidx.work.WorkerParameters
import com.omnimonitor.app.core.update.ReleaseUpdater
import com.omnimonitor.app.core.update.UpdateConfig
import com.omnimonitor.app.core.update.UpdateReceiver
import com.omnimonitor.app.core.update.UpdateWorker

/** OmniSentinel's updater. Android asks the user before each install. */
object AppUpdater : ReleaseUpdater(
    UpdateConfig(
        appName = "OmniSentinel",
        apkName = "app-sentinel-release.apk",
        prefsName = "omnisentinel_updates",
        receiver = AppUpdateReceiver::class.java,
        channel = SentinelChannels.UPDATES,
        notificationId = 4208,
        openApp = { context ->
            Intent(context, SentinelMainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        },
        whereToFind = "Open Harden, App Updates"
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
