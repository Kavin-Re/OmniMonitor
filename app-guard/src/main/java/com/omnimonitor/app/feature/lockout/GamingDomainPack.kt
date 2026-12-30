package com.omnimonitor.app.feature.lockout

object GamingDomainPack {
    val CLOUD_GAMING_DOMAINS: Set<String> = setOf(
        "play.geforcenow.com",
        "xbox.com",
        "luna.amazon.com",
        "boosteroid.com",
        "now.gg"
    )

    val WEB_GAME_DOMAINS: Set<String> = setOf(
        "poki.com",
        "crazygames.com",
        "itch.io",
        "roblox.com",
        "miniclip.com",
        "kongregate.com",
        "coolmathgames.com",
        "krunker.io",
        "agar.io",
        "slither.io",
        "lichess.org",
        "chess.com"
    )

    val ALL_GAMING_DOMAINS: Set<String> = CLOUD_GAMING_DOMAINS + WEB_GAME_DOMAINS

    fun matchesGamingDomain(hostOrUrl: String, customDomains: Set<String> = emptySet()): String? {
        val rawHost = hostOrUrl.trim()
            .lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore(" ")
            .substringBefore("/")
            .substringBefore("?")
            .substringBefore(":")
        if (rawHost.isBlank()) return null
        val cleaned = if (rawHost.endsWith(".translate.goog")) {
            rawHost.removeSuffix(".translate.goog").replace('-', '.')
        } else {
            rawHost
        }

        val pool = ALL_GAMING_DOMAINS + customDomains.map { it.lowercase() }
        return pool.firstOrNull { domain ->
            cleaned == domain || cleaned.endsWith(".$domain")
        }
    }
}
