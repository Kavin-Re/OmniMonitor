package com.omnimonitor.app.core.update

import android.content.Context
import android.content.Intent
import com.omnimonitor.app.core.notifications.AlertChannel

/** What differs between the apps of this project when they update themselves. */
class UpdateConfig(
    val appName: String,
    /** The exact name that `.github/workflows/release.yml` gives this app's APK. */
    val apkName: String,
    val prefsName: String,
    val receiver: Class<out UpdateReceiver>,
    val channel: AlertChannel,
    val notificationId: Int,
    /** Opens the page with the App Updates section. */
    val openApp: (Context) -> Intent,
    /** How the user finds that page, for a notification. */
    val whereToFind: String,
    /** True when Android lets this app install without asking, as it does for a Device Owner. */
    val silentInstallAllowed: (Context) -> Boolean = { false },
    /** Called just before Android's install dialog opens on top of this app. */
    val beforeConfirm: (Context) -> Unit = {},
    val onInstallFailed: suspend (Context, detail: String) -> Unit = { _, _ -> }
)
