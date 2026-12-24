package com.omnimonitor.app.core.security

import android.app.Activity
import android.view.WindowManager

object AppLockGuard {
    @Volatile
    var appLockEnabled: Boolean = false

    @Volatile
    var flagSecureEnabled: Boolean = false

    fun applyFlagSecure(activity: Activity?, enabled: Boolean) {
        val window = activity?.window ?: return
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
