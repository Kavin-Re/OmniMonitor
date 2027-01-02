package com.omnimonitor.app.feature.lockout

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.VisibleForTesting

/**
 * Opens the lock screen and checks that it really appeared. Android drops a background activity start without
 * an error, so a start that did not throw proves nothing.
 */
object BlockerLauncher {
    const val CONFIRM_DELAY_MS = 700L

    enum class Route { OVERLAY, ACCESSIBILITY, NONE }

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var pendingCheck: Runnable? = null

    @Volatile
    private var lockScreenVisible = false

    /** Starts the activity. Replaced in tests by one that silently does nothing. */
    @VisibleForTesting
    internal var starter: (Context, Intent) -> Unit = ::startWithOptions

    /** Covers the app and goes Home. Returns false when the accessibility service is off. */
    @VisibleForTesting
    internal var fallback: (String) -> Boolean = UrlBarGamingWatcherService::shieldAndGoHome

    fun onLockScreenVisible(visible: Boolean) {
        lockScreenVisible = visible
        if (visible) {
            cancelCheck()
        }
    }

    val isLockScreenVisible: Boolean get() = lockScreenVisible

    /** Only now: while the page still opens, Android lets touches through to the app below it. */
    fun onLockScreenDrawn() {
        if (lockScreenVisible) UrlBarGamingWatcherService.hideShield()
    }

    /** Returns how the lock screen was asked for. [Route.NONE] means that neither permission is available. */
    fun launch(context: Context, intent: Intent): Route {
        val service = UrlBarGamingWatcherService.instance
        val route = when {
            Settings.canDrawOverlays(context) -> Route.OVERLAY
            service != null -> Route.ACCESSIBILITY
            else -> Route.NONE
        }
        val reason = intent.getStringExtra(LockedAppActivity.EXTRA_REASON) ?: "App paused by OmniGuard"
        val started = runCatching {
            starter(if (route == Route.ACCESSIBILITY && service != null) service else context, intent)
        }.isSuccess
        if (started) scheduleCheck(context.applicationContext, reason) else coverAndLeave(context, reason)
        return route
    }

    /**
     * Opens a dialog that only informs. When Android does not allow it, the app below stays as it is: nobody is sent
     * Home because a message could not be shown.
     */
    fun launchOptional(context: Context, intent: Intent): Boolean {
        val service = UrlBarGamingWatcherService.instance
        val starterContext = when {
            Settings.canDrawOverlays(context) -> context
            service != null -> service
            else -> return false
        }
        return runCatching { starter(starterContext, intent) }.isSuccess
    }

    private fun startWithOptions(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            val options = ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            }.toBundle()
            context.startActivity(intent, options)
        } else {
            context.startActivity(intent)
        }
    }

    @Synchronized
    private fun scheduleCheck(context: Context, reason: String) {
        // An earlier check stays in place, so a launch every few hundred milliseconds cannot postpone it for ever.
        if (pendingCheck != null) return
        val check = Runnable {
            synchronized(this) { pendingCheck = null }
            if (!lockScreenVisible) coverAndLeave(context, reason)
        }
        pendingCheck = check
        handler.postDelayed(check, CONFIRM_DELAY_MS)
    }

    @Synchronized
    private fun cancelCheck() {
        pendingCheck?.let(handler::removeCallbacks)
        pendingCheck = null
    }

    private fun coverAndLeave(context: Context, reason: String) {
        if (fallback(reason)) return
        // Without the accessibility service, going Home is the only thing left. It is allowed with the overlay permission.
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
