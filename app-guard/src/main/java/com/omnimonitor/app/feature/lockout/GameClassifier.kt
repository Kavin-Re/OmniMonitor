package com.omnimonitor.app.feature.lockout

import android.content.pm.ApplicationInfo

enum class GameClassification {
    AUTO_CATEGORY_GAME,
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

    private val PWA_PREFIXES = listOf(
        "org.chromium.webapk.",
        "com.sec.android.app.sbrowser.webapk.",
        "com.microsoft.emmx.webapk.",
        "com.google.android.instantapps."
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
        if (PWA_PREFIXES.any { info.packageName.startsWith(it) }) {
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
