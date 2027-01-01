package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.Build
import android.security.advancedprotection.AdvancedProtectionManager

/**
 * Android's Advanced Protection. From Android 17 it takes accessibility access away from every app that is not an
 * accessibility tool, and OmniGuard is not one. Limits of apps still work then through Usage Access and the overlay.
 */
object AdvancedProtection {
    const val WHY_WATCHER_IS_OFF = "Android's Advanced Protection is on, and it does not allow OmniGuard's website and app watcher. " +
        "Time limits of apps still work. Websites are limited only by the Local DNS Sinkhole."

    private const val ANDROID_17 = 37

    @androidx.annotation.VisibleForTesting
    internal var readMode: (Context) -> Boolean = ::read

    private fun read(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && runCatching {
        context.getSystemService(AdvancedProtectionManager::class.java)?.isAdvancedProtectionEnabled == true
    }.getOrDefault(false)

    fun blocksWatcher(context: Context, sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk >= ANDROID_17 && readMode(context)

    internal fun resetForTest() {
        readMode = ::read
    }
}
