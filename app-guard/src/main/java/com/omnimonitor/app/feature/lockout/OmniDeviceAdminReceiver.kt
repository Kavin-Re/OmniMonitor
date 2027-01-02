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
     * can get in between. After the answer Settings asks once more, in a dialog that is closed after unlocking.
     */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        if (SelfProtection.mustBlock(context)) {
            // The lock of the accessibility service keeps the fingerprint. lockNow() makes Android ask for the PIN.
            if (!lockPhone()) SelfProtection.lockThroughAdmin(context)
            inBackground {
                SelfProtection.reportTampering(
                    context, "DEVICE_ADMIN_REMOVAL_REFUSED", "OmniGuard stayed on",
                    "A protected settings page was closed.", NOTIFICATION_ID
                )
            }
        }
        return SelfProtectionPolicy.ADMIN_WARNING
    }

    override fun onEnabled(context: Context, intent: Intent) {
        SelfProtection.setAdminLost(context, false)
        inBackground { record(context, "DEVICE_ADMIN_ON", "Device admin was turned on") }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        val byOwner = SelfProtection.wasJustReleased() || !SelfProtection.mustBlock(context)
        SelfProtection.setAdminLost(context, !byOwner)
        if (!byOwner) {
            // After "Deactivate & uninstall" Android stops this app as soon as this method is done. This is the last chance.
            if (!lockPhone()) SelfProtection.lockThroughAdmin(context)
            UrlBarGamingWatcherService.watchPages()
        }
        inBackground {
            if (byOwner) {
                record(context, "DEVICE_ADMIN_OFF", "Device admin was turned off")
            } else {
                SelfProtection.reportTampering(
                    context, "DEVICE_ADMIN_REMOVED", "OmniGuard needs a parent",
                    "One of its protections was turned off without the PIN. Tap to turn it on again.", NOTIFICATION_ID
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
        internal var lockPhone: () -> Boolean = UrlBarGamingWatcherService::lockAndCloseLater
    }
}
