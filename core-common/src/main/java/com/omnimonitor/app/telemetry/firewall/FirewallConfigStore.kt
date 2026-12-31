package com.omnimonitor.app.telemetry.firewall

import android.content.Context

/** What the user asked the firewall to do. Kept on disk, so it still holds after the process was killed. */
data class FirewallConfig(
    val enabled: Boolean = false,
    val blockedPackages: Set<String> = emptySet(),
    val gamingDomainPackEnabled: Boolean = false,
    val dnsSinkholeMode: Boolean = false,
    val blockTrackers: Boolean = true
)

internal object FirewallConfigStore {
    private const val PREFS = "omni_firewall_config"

    fun load(context: Context): FirewallConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return FirewallConfig(
            enabled = p.getBoolean("enabled", false),
            blockedPackages = p.getStringSet("blocked", emptySet()).orEmpty().toSet(),
            gamingDomainPackEnabled = p.getBoolean("gaming_pack", false),
            dnsSinkholeMode = p.getBoolean("dns_mode", false),
            blockTrackers = p.getBoolean("block_trackers", true)
        )
    }

    fun save(context: Context, config: FirewallConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", config.enabled)
            .putStringSet("blocked", config.blockedPackages)
            .putBoolean("gaming_pack", config.gamingDomainPackEnabled)
            .putBoolean("dns_mode", config.dnsSinkholeMode)
            .putBoolean("block_trackers", config.blockTrackers)
            .apply()
    }
}

/** What the tunnel should do right now. */
internal sealed interface TunnelPlan {
    /** Drops everything these installed apps send. */
    data class BlockApps(val packages: Set<String>) : TunnelPlan
    data object DnsOnly : TunnelPlan
    data object Off : TunnelPlan

    companion object {
        /**
         * Only apps that are still installed count. A tunnel that is allowed for no app at all is not empty:
         * Android then applies it to every app, and the whole phone goes offline.
         */
        fun of(config: FirewallConfig, ownPackage: String, isInstalled: (String) -> Boolean): TunnelPlan {
            val blocked = config.blockedPackages.filter { it != ownPackage && isInstalled(it) }.toSet()
            return when {
                !config.enabled -> Off // Switched off while this start was still waiting.
                blocked.isNotEmpty() -> BlockApps(blocked)
                config.dnsSinkholeMode -> DnsOnly
                else -> Off
            }
        }
    }
}
