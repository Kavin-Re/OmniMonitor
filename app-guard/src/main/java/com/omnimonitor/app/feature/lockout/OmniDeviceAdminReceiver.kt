package com.omnimonitor.app.feature.lockout

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class OmniDeviceAdminReceiver : DeviceAdminReceiver() {
    /**
     * Settings waits two seconds for this answer and then removes the admin without asking, so nothing slow may run
     * here. It also blocks app starts and app overlays meanwhile: only the accessibility service or a screen lock
     * can get in between.
     */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        if (SelfProtection.mustBlock(context)) {
            val left = leaveSettings(GuardSurface.DEVICE_ADMIN.explanation)
            if (!left) runCatching { getManager(context).lockNow() }
            inBackground {
                SelfProtection.reportTampering(
                    context, "DEVICE_ADMIN_REMOVAL_REFUSED", "Somebody tried to turn off OmniGuard",
                    "The device admin page was closed. Open OmniGuard to remove it with your PIN.", NOTIFICATION_ID
                )
            }
        }
        return "OmniGuard can be uninstalled and force stopped once this is off. The owner can turn it off in OmniGuard."
    }

    override fun onEnabled(context: Context, intent: Intent) {
        inBackground { record(context, "DEVICE_ADMIN_ON", "Device admin was turned on") }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        val byOwner = SelfProtection.wasJustReleased() || !SelfProtection.mustBlock(context)
        inBackground {
            if (byOwner) {
                record(context, "DEVICE_ADMIN_OFF", "Device admin was turned off")
            } else {
                SelfProtection.reportTampering(
                    context, "DEVICE_ADMIN_REMOVED", "OmniGuard can be uninstalled now",
                    "Its device admin was turned off without your PIN. Tap to turn it on again.", NOTIFICATION_ID
                )
            }
        }
    }

    private suspend fun record(context: Context, type: String, detail: String) {
        OwnerAuth.recordEvent(AppDatabase.getInstance(context).lockDao(), type, detail)
    }

    private fun inBackground(work: suspend () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch { runCatching { work() } }
    }

    companion object {
        const val NOTIFICATION_ID = 9423

        /** Replaced in tests. */
        @androidx.annotation.VisibleForTesting
        internal var leaveSettings: (String) -> Boolean = UrlBarGamingWatcherService::shieldAndGoHome
    }
}
