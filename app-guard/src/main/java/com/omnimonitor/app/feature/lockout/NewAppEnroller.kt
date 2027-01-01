package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Adds games, web apps and other YouTube apps to the daily limit without a tap. Used when an app is installed, when the
 * guard starts, and when an app is opened for the first time, because the Play Store may name its category late.
 */
object NewAppEnroller {
    private val mutex = Mutex()

    /** Looks at [packages], or at every installed app. An app that has a row stays as it is: the owner decided on it. */
    suspend fun enroll(context: Context, packages: Collection<String>? = null): Set<String> = mutex.withLock {
        val dao = AppDatabase.getInstance(context).lockDao()
        val ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
        if (dao.getRule(ruleId) == null) return emptySet() // Not set up yet. The setup adds what is installed.
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val decided = dao.getMembersForRule(ruleId).filter { it.userSerial == userSerial }.mapTo(mutableSetOf()) { it.packageName }
        val candidates = packages?.filter { it !in decided }
        if (candidates?.isEmpty() == true) return emptySet()
        val added = linkedSetOf<String>()
        for (app in GameLockoutCoordinator.discoverInstalledGames(context, ruleId, candidates)) {
            // A browser is limited by its pages, never as a whole.
            if (app.packageName in decided || !app.includedInPool || UrlBarGamingWatcher.isBrowser(app.packageName)) continue
            dao.upsertMember(
                LockRuleMemberEntity(
                    ruleId = ruleId,
                    packageName = app.packageName,
                    userSerial = userSerial,
                    signerSha256 = ReinstallGuard.getSignerSha256(context, app.packageName),
                    source = app.classification.name,
                    excluded = false
                )
            )
            dao.insertLockEvent(
                LockEventEntity(
                    timestampUtc = System.currentTimeMillis(),
                    elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    bootId = "runtime",
                    ruleId = ruleId,
                    packageName = app.packageName,
                    userSerial = userSerial,
                    eventType = "NEW_APP_LIMITED",
                    detail = app.classification.name,
                    metadataJson = null
                )
            )
            added += app.packageName
        }
        added
    }
}
