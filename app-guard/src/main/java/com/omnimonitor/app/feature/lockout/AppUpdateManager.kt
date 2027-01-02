package com.omnimonitor.app.feature.lockout

import android.content.Intent
import android.os.SystemClock
import com.omniguard.app.BuildConfig
import com.omniguard.app.GuardMainActivity
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.update.ReleaseUpdater
import com.omnimonitor.app.core.update.UpdateConfig
import com.omnimonitor.app.core.update.UpdateReceiver

/** OmniGuard's updater. A Device Owner installs without asking. */
object AppUpdateManager : ReleaseUpdater(
    UpdateConfig(
        appName = "OmniGuard",
        apkName = if (BuildConfig.SHARED_PHONE_ONLY) "app-guard-sharedPhone-release.apk" else "app-guard-family-release.apk",
        prefsName = "omniguard_ota_prefs",
        receiver = UpdateInstallReceiver::class.java,
        channel = GuardChannels.UPDATES,
        notificationId = 4208,
        openApp = { context ->
            Intent(context, GuardMainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(GuardMainActivity.EXTRA_NAVIGATE_TO, "guard")
        },
        whereToFind = "Open Guard, App Updates",
        silentInstallAllowed = DeviceOwnerEnforcer::isDeviceOwner,
        beforeConfirm = { OwnerWindow.onUpdateQuestion() },
        onInstallFailed = { context, detail ->
            AppDatabase.getInstance(context).lockDao().insertLockEvent(
                LockEventEntity(
                    timestampUtc = System.currentTimeMillis(),
                    elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    bootId = "ota",
                    ruleId = null,
                    packageName = context.packageName,
                    userSerial = 0,
                    eventType = "OTA_FAILED",
                    detail = detail,
                    metadataJson = null
                )
            )
        }
    )
)

/** The result of an install. Logs OTA_FAILED as well. */
class UpdateInstallReceiver : UpdateReceiver() {
    override val updater get() = AppUpdateManager
}
