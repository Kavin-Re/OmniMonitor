package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.telemetry.firewall.FirewallNotice
import com.omnimonitor.app.telemetry.firewall.FirewallProblem
import com.omnimonitor.app.telemetry.firewall.FirewallState
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Speaks up once when the DNS sinkhole stops filtering without the owner having switched it off. */
object WebFilterWatch {
    /** Opens Android's VPN question, see GuardMainActivity. */
    const val ROUTE = "web_filter"
    const val NOTIF_ID = 4211
    private const val PREFS = "omni_web_filter"
    private const val KEY_OPEN_PROBLEM = "open_problem"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Call from the application, because Android can start the sinkhole without any screen. */
    fun install() {
        LocalFirewallVpnService.notice = FirewallNotice("OmniGuard web filter", "Blocks web games inside other apps on this phone")
        LocalFirewallVpnService.onHealthChanged = ::onHealthChanged
    }

    /** True while the owner wants names to be filtered. */
    fun isWanted(firewall: FirewallState): Boolean = firewall.gamingDomainPackEnabled && firewall.dnsSinkholeMode

    fun isWorking(firewall: FirewallState): Boolean =
        firewall.isActive && firewall.dnsSinkholeMode && !firewall.dnsSinkholePaused && !firewall.bypassedByPrivateDns

    fun onHealthChanged(context: Context, problem: FirewallProblem?) {
        scope.launch { runCatching { handle(context, problem) } }
    }

    internal suspend fun handle(context: Context, problem: FirewallProblem?, nowUtc: Long = System.currentTimeMillis()) {
        val config = LocalFirewallVpnService.config(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (problem == null || !config.gamingDomainPackEnabled || !config.dnsSinkholeMode) {
            prefs.edit().remove(KEY_OPEN_PROBLEM).apply()
            context.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
            return
        }
        // The monitor asks again after each restart. One problem is one message, until the filter works again.
        if (prefs.getString(KEY_OPEN_PROBLEM, null) == problem.name) return
        prefs.edit().putString(KEY_OPEN_PROBLEM, problem.name).apply()

        val body = when (problem) {
            FirewallProblem.REVOKED -> "Another VPN or Android's settings stopped it. Web games and YouTube that open " +
                "inside other apps are not blocked now."
            FirewallProblem.BYPASSED -> "Private DNS is set to a provider, so it goes around the filter. Set it to " +
                "Automatic in Android's network settings."
        }
        OwnerAuth.recordEvent(
            AppDatabase.getInstance(context).lockDao(),
            if (problem == FirewallProblem.REVOKED) "VPN_REVOKED" else "WEB_FILTER_BYPASSED", body, nowUtc
        )
        OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P1_ACTION_REQUIRED,
            dedupKey = "web_filter_${problem.name}",
            title = "The web filter is off",
            body = body,
            targetRoute = if (problem == FirewallProblem.REVOKED) ROUTE else "lockout",
            actionLabel = if (problem == FirewallProblem.REVOKED) "Turn On Again" else null,
            cooldownMs = 0L,
            notificationId = NOTIF_ID
        )
        ProtectionHeartbeat.tellParent(context, ProtectionGap(nowUtc, nowUtc, webFilterOnly = true))
    }

    /** Null when the filter can start at once. Otherwise Android's question, which needs an activity. */
    fun turnOnAgain(context: Context): Intent? {
        val config = LocalFirewallVpnService.config(context)
        if (!config.gamingDomainPackEnabled || !config.dnsSinkholeMode) return null
        VpnService.prepare(context)?.let { return it }
        start(context)
        return null
    }

    fun start(context: Context) {
        ContextCompat.startForegroundService(
            context,
            Intent(context, LocalFirewallVpnService::class.java).setAction(LocalFirewallVpnService.ACTION_START)
        )
    }
}
