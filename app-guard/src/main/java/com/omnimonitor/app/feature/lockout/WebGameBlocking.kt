package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.dns.DnsDomainRuleRegistry
import com.omnimonitor.app.telemetry.firewall.FirewallState
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Blocks web games by name in the DNS sinkhole. The choice is saved and applied when the process starts. */
object WebGameBlocking {
    private const val LOG_INTERVAL_MS = 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastLogged = ConcurrentHashMap<String, Long>()

    /** Call from the application, so that the names are known before Android restarts the sinkhole by itself. */
    fun install(context: Context) {
        val app = context.applicationContext
        val config = LocalFirewallVpnService.config(app)
        DnsDomainRuleRegistry.blockGamingDomains = config.gamingDomainPackEnabled
        DnsDomainRuleRegistry.customDomainMatcher = if (config.gamingDomainPackEnabled) ::shouldBlock else null
        DnsDomainRuleRegistry.onNameBlocked = { name -> log(app, name) }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        // Trackers are left alone here: blocking them breaks sign-in in some apps, and nobody asked for it.
        LocalFirewallVpnService.updateConfig(context) {
            it.copy(gamingDomainPackEnabled = enabled, blockTrackers = false)
        }
        install(context)
    }

    /** Prepares the sinkhole. The caller then asks for the VPN permission and starts the service. */
    fun setSinkholeEnabled(context: Context, enabled: Boolean) {
        LocalFirewallVpnService.setDnsSinkholeMode(context, enabled)
        DeviceOwnerEnforcer.syncSinkholeHardening(context, enabled)
        if (enabled) setEnabled(context, true) else WebFilterWatch.onHealthChanged(context, null)
    }

    /** Browsers are read on screen. A page inside another app has no address bar, so only the sinkhole can stop it. */
    fun inAppPagesNote(firewall: FirewallState): String? = when {
        !firewall.gamingDomainPackEnabled -> null
        firewall.isActive && firewall.dnsSinkholeMode && !firewall.dnsSinkholePaused && !firewall.bypassedByPrivateDns -> null
        else -> "Covers browsers only. Pages that open inside other apps (Telegram, Discord, Reddit) also need the " +
            "web filter below, which is not filtering now."
    }

    /** Runs for every name lookup, so it asks only what is in memory. */
    internal fun shouldBlock(domain: String): Boolean {
        if (ParentModeManager.isActive()) return false
        if (GamingDomainPack.matchesGamingDomain(domain) != null) return true
        return SharedAppSessionManager.isSharedTarget("webgame:$domain") && !GameLockoutCoordinator.isYoutubePassOpen() &&
            SharedAppSessionManager.getActiveAdultSession()?.targetKey != SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY
    }

    private fun log(context: Context, name: String) {
        val now = SystemClock.elapsedRealtime()
        val last = lastLogged[name]
        if (last != null && now - last < LOG_INTERVAL_MS) return
        if (lastLogged.size > 200) lastLogged.clear()
        lastLogged[name] = now
        scope.launch {
            runCatching {
                AppDatabase.getInstance(context).lockDao().insertLockEvent(
                    LockEventEntity(
                        timestampUtc = System.currentTimeMillis(), elapsedRealtimeMs = now, bootId = "runtime",
                        ruleId = null, packageName = null, userSerial = null,
                        eventType = "WEB_GAME_NAME_BLOCKED", detail = name, metadataJson = null
                    )
                )
            }
        }
    }
}
