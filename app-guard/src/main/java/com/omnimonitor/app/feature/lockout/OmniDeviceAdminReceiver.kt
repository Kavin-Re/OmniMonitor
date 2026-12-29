package com.omnimonitor.app.feature.lockout

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

class OmniDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "Disabling OmniMonitor Device Admin removes uninstall friction for your lockout rules."
    }
}
