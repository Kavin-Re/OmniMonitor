package com.omnimonitor.app.feature.lockout

import android.content.pm.ApplicationInfo

enum class GameClassification {
    AUTO_CATEGORY_GAME,
    AUTO_WEB_APP,
    AUTO_YOUTUBE_CLIENT,
    MANUAL_INCLUDE,
    MANUAL_EXCLUDE,
    PWA_HEURISTIC_CANDIDATE,
    NEVER_AUTO_LOCK,
    NON_GAME
}

data class GameCandidateInfo(
    val packageName: String,
    val category: Int,
    val manualOverride: String? = null, // "INCLUDE" | "EXCLUDE" | null
    val pwaConfirmedByUser: Boolean = false
)

object GameClassifier {
    val NEVER_AUTO_LOCK_PACKAGES: Set<String> = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.google.android.gms",
        "com.google.android.gsf"
    )

    /** Websites installed as an app. They have no address bar, so nothing tells a game from another page. */
    private val WEB_APP_PREFIXES = listOf(
        "org.chromium.webapk.",
        "com.sec.android.app.sbrowser.webapk.",
        "com.microsoft.emmx.webapk."
    )

    private const val INSTANT_APPS_PREFIX = "com.google.android.instantapps."

    private val YOUTUBE_CLIENT_PACKAGES = setOf(
        "net.newpipe.app",
        "com.futo.platformplayer", // Grayjay
        "org.polymorphicshade.tubular",
        "app.smarttube",
        "app.smarttube.fdroid",
        "org.smarttube.stable",
        "org.smarttube.beta"
    )

    /** Forks and test builds keep these words in their names: "InfinityLoop1309.NewPipeEnhanced", "….libretube.debug". */
    private val YOUTUBE_CLIENT_WORDS = listOf(
        "newpipe", "pipepipe", "libretube", "grayjay", "skytube", "freetube", "clipious", "smarttubetv"
    )

    private val SUGGESTED_GAME_PREFIXES = listOf(
        "com.supercell.",
        "com.mojang.",
        "com.roblox.",
        "com.tencent.ig",
        "com.pubg.",
        "com.riotgames.",
        "com.garena.",
        "com.activision.",
        "com.gameloft.",
        "com.mihoyo.",
        "com.epicgames."
    )

    fun isWebApp(packageName: String): Boolean = WEB_APP_PREFIXES.any { packageName.startsWith(it) }

    /** Apps that play YouTube but are not YouTube itself, which the owner decides about in the setup. */
    fun isYoutubeClient(packageName: String): Boolean {
        val name = packageName.lowercase()
        if (packageName in YOUTUBE_CLIENT_PACKAGES || YOUTUBE_CLIENT_WORDS.any { it in name }) return true
        // ReVanced, Vanced and similar copies: "app.revanced.android.youtube".
        return name.endsWith(".android.youtube") && !name.startsWith("com.google.")
    }

    fun isSuggestedGame(packageName: String): Boolean {
        if (packageName in NEVER_AUTO_LOCK_PACKAGES) return false
        return SUGGESTED_GAME_PREFIXES.any { packageName.startsWith(it, ignoreCase = true) }
    }

    fun classify(info: GameCandidateInfo): GameClassification {
        if (info.packageName in NEVER_AUTO_LOCK_PACKAGES) {
            return GameClassification.NEVER_AUTO_LOCK
        }
        when (info.manualOverride) {
            "INCLUDE" -> return GameClassification.MANUAL_INCLUDE
            "EXCLUDE" -> return GameClassification.MANUAL_EXCLUDE
        }
        if (info.category == ApplicationInfo.CATEGORY_GAME || isSuggestedGame(info.packageName)) {
            return GameClassification.AUTO_CATEGORY_GAME
        }
        if (isWebApp(info.packageName)) return GameClassification.AUTO_WEB_APP
        if (isYoutubeClient(info.packageName)) return GameClassification.AUTO_YOUTUBE_CLIENT
        if (info.packageName.startsWith(INSTANT_APPS_PREFIX)) {
            return if (info.pwaConfirmedByUser) {
                GameClassification.MANUAL_INCLUDE
            } else {
                GameClassification.PWA_HEURISTIC_CANDIDATE
            }
        }
        return GameClassification.NON_GAME
    }

    fun isIncludedInPool(info: GameCandidateInfo): Boolean {
        return when (classify(info)) {
            GameClassification.AUTO_CATEGORY_GAME,
            GameClassification.AUTO_WEB_APP,
            GameClassification.AUTO_YOUTUBE_CLIENT,
            GameClassification.MANUAL_INCLUDE -> true
            GameClassification.MANUAL_EXCLUDE,
            GameClassification.PWA_HEURISTIC_CANDIDATE,
            GameClassification.NEVER_AUTO_LOCK,
            GameClassification.NON_GAME -> false
        }
    }

    /**
     * Discovers package names across all accessible user profiles (Work Profile, Dual Apps, Private Space)
     * using LauncherApps.getProfiles().
     */
    fun discoverCrossProfilePackages(context: android.content.Context): Set<String> {
        val la = context.getSystemService(android.content.Context.LAUNCHER_APPS_SERVICE) as? android.content.pm.LauncherApps
            ?: return emptySet()
        val found = linkedSetOf<String>()
        runCatching {
            for (profile in la.profiles) {
                for (activity in la.getActivityList(null, profile)) {
                    val pkg = activity.applicationInfo.packageName
                    if (pkg.isNotBlank()) found += pkg
                }
            }
        }
        return found
    }
}
