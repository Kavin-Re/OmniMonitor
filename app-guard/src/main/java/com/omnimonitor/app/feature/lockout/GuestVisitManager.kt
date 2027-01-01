package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omniguard.app.GuardSyncWorker
import org.json.JSONArray
import org.json.JSONObject

object GuestVisitManager {
    private const val PREFS = "omnimonitor_guest_visit"
    private const val KEY_ACTIVE = "guest_active"
    private const val KEY_END_ELAPSED_MS = "guest_end_elapsed_ms"
    private const val KEY_END_UTC_MS = "guest_end_utc_ms"
    private const val KEY_BOOT_COUNT = "guest_boot_count"
    private const val KEY_SNAPSHOT = "guest_snapshot"
    const val GUEST_TIMER_KEY = "guest_visit"

    val GUEST_YOUTUBE_PACKAGES = setOf(
        "com.google.android.youtube",
        "com.google.android.apps.youtube.music",
        "app.revanced.android.youtube",
        "app.revanced.android.apps.youtube.music",
        "com.vanced.android.youtube",
        "org.schabi.newpipe",
        "InfinityLoop1309.NewPipeEnhanced",
        "com.github.libretube",
        "com.futo.platformplayer",
        "com.samsung.android.game.gamehome"
    )

    suspend fun startGuestVisit(
        context: Context,
        dao: LockDao,
        durationMinutes: Int,
        nowUtc: Long,
        nowElapsed: Long = SystemClock.elapsedRealtime()
    ) {
        val safeMin = durationMinutes.coerceIn(1, 43_200)
        val durationMs = safeMin * 60_000L
        val bootCount = safeBootCount(context)
        val endElapsed = nowElapsed + durationMs
        val endUtc = nowUtc + durationMs

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Starting again while a visit runs only changes its end, so the first snapshot stays the one to restore.
        val extending = prefs.getBoolean(KEY_ACTIVE, false)
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong(KEY_END_ELAPSED_MS, endElapsed)
            .putLong(KEY_END_UTC_MS, endUtc)
            .putInt(KEY_BOOT_COUNT, bootCount)
            .apply()

        dao.upsertTimer(
            LockTimerEntity(
                timerKey = GUEST_TIMER_KEY,
                ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                packageName = "com.google.android.youtube",
                userSerial = ReinstallGuard.currentUserSerial(context),
                timerType = "GUEST_VISIT",
                startedAtUtc = nowUtc,
                expiresAtUtc = endUtc,
                lastActiveElapsedMs = endElapsed,
                bootId = bootCount.toString(),
                active = true
            )
        )

        if (extending) {
            GameLockoutCoordinator.startEnforcementService(context)
            return
        }
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
        val sleepWasOn = GameLockoutCoordinator.sleepSchedule.enabled
        val before = dao.getMembersForRule(rule.ruleId)
        // Saved before anything changes, so a crash half way through still restores.
        saveSnapshot(context, rule.enabled, sleepWasOn, before, after = before)

        GameLockoutCoordinator.activateChildProtectionDefaults(context, includeYoutube = true)
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val alreadyLimited = before.filter { !it.excluded }.map { it.packageName }.toSet()
        GUEST_YOUTUBE_PACKAGES.filter { it !in alreadyLimited }.forEach { pkg ->
            dao.upsertMember(
                LockRuleMemberEntity(
                    ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                    packageName = pkg,
                    userSerial = userSerial,
                    signerSha256 = ReinstallGuard.getSignerSha256(context, pkg),
                    source = "GUEST_VISIT",
                    excluded = false
                )
            )
        }
        // Auto-include YouTube-labeled Chromium WebAPKs
        runCatching {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0).forEach { app ->
                if (app.packageName.startsWith("org.chromium.webapk.") && app.packageName !in alreadyLimited) {
                    val label = pm.getApplicationLabel(app).toString()
                    if (label.contains("YouTube", ignoreCase = true)) {
                        dao.upsertMember(
                            LockRuleMemberEntity(
                                ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                                packageName = app.packageName,
                                userSerial = userSerial,
                                signerSha256 = ReinstallGuard.getSignerSha256(context, app.packageName),
                                source = "GUEST_VISIT_WEBAPK",
                                excluded = false
                            )
                        )
                    }
                }
            }
        }

        saveSnapshot(context, rule.enabled, sleepWasOn, before, after = dao.getMembersForRule(rule.ruleId))
        GameLockoutCoordinator.startEnforcementService(context)
        GuardSyncWorker.schedule(context)
    }

    suspend fun endGuestVisit(context: Context, dao: LockDao) {
        dao.deactivateTimer(GUEST_TIMER_KEY)
        restoreSnapshot(context, dao)
        dao.deleteMembersBySources(listOf("GUEST_VISIT", "GUEST_VISIT_WEBAPK"))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        // A YouTube app that came during the visit had only a row of the visit.
        NewAppEnroller.enroll(context)
        GameLockoutCoordinator.releaseAllLocks(context)
    }

    /** Records the state before the visit, and the member rows the visit wrote, to tell them from later edits. */
    private fun saveSnapshot(
        context: Context,
        ruleEnabled: Boolean,
        sleepEnabled: Boolean,
        before: List<LockRuleMemberEntity>,
        after: List<LockRuleMemberEntity>
    ) {
        val json = JSONObject()
            .put("ruleEnabled", ruleEnabled)
            .put("sleepEnabled", sleepEnabled)
            .put("before", JSONArray(before.map(::toJson)))
            .put("after", JSONArray(after.map(::toJson)))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SNAPSHOT, json.toString()).commit()
    }

    private suspend fun restoreSnapshot(context: Context, dao: LockDao) {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SNAPSHOT, null) ?: return
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val before = membersFrom(json.getJSONArray("before"))
        val written = membersFrom(json.getJSONArray("after")).filter { it !in before }.toSet()
        val current = dao.getMembersForRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID).toSet()
        for (row in written) {
            if (row !in current) continue // The owner changed or removed it during the visit.
            val old = before.firstOrNull { it.packageName == row.packageName && it.userSerial == row.userSerial }
            if (old != null) dao.upsertMember(old) else dao.deleteMember(row.ruleId, row.packageName, row.userSerial)
        }
        val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
        if (rule != null && rule.enabled && !json.getBoolean("ruleEnabled")) dao.upsertRule(rule.copy(enabled = false))
        if (!json.getBoolean("sleepEnabled")) GameLockoutCoordinator.setScheduleEnabled(context, "sleep", false)
    }

    private fun toJson(m: LockRuleMemberEntity) = JSONObject()
        .put("ruleId", m.ruleId).put("pkg", m.packageName).put("user", m.userSerial)
        .putOpt("signer", m.signerSha256).put("source", m.source).put("excluded", m.excluded)

    private fun membersFrom(array: JSONArray) = (0 until array.length()).map { i ->
        val o = array.getJSONObject(i)
        LockRuleMemberEntity(
            o.getString("ruleId"), o.getString("pkg"), o.getInt("user"),
            if (o.has("signer")) o.getString("signer") else null, o.getString("source"), o.getBoolean("excluded")
        )
    }

    /**
     * Monotonic expiry check: requires elapsedRealtime expiry (same boot) OR network-synced / auto-time UTC expiry
     * so offline forward-clocking cannot auto-expire a Guest Visit early, while offline reboots still terminate.
     */
    suspend fun isGuestVisitActive(
        context: Context,
        dao: LockDao,
        nowUtc: Long,
        nowElapsed: Long = SystemClock.elapsedRealtime(),
        isNetworkSynced: Boolean = TrustedTimeClock.now(context = context).isNetworkSynced
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) return false
        val savedBoot = prefs.getInt(KEY_BOOT_COUNT, -1)
        val endElapsed = prefs.getLong(KEY_END_ELAPSED_MS, 0L)
        val endUtc = prefs.getLong(KEY_END_UTC_MS, 0L)
        val sameBoot = savedBoot == safeBootCount(context)

        val expired = if (sameBoot && endElapsed > 0L) {
            nowElapsed >= endElapsed
        } else {
            (isNetworkSynced || TrustedTimeClock.isAutoTimeEnabled(context)) && endUtc > 0L && nowUtc >= endUtc
        }
        if (expired) {
            endGuestVisit(context, dao)
            return false
        }
        return true
    }

    fun isDormancyExempt(context: Context): Boolean {
        val autoRevokeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.packageManager.isAutoRevokeWhitelisted }.getOrDefault(true)
        } else true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        return autoRevokeOk && batteryOk
    }

    private fun safeBootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0) }.getOrDefault(0)
}
