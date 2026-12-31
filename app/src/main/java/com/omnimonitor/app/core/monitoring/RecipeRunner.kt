package com.omnimonitor.app.core.monitoring

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.PowerManager
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.notifications.PostResult
import com.omnimonitor.app.core.rules.AlertRule
import com.omnimonitor.app.core.rules.AutomationRulesEngine
import com.omnimonitor.app.core.rules.RuleEvalState
import com.omnimonitor.app.core.timeline.TimelineRepository
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Runs the recipes that are switched on in Settings. "data_saver" is the one exception: it changes the 80% data
 * plan alert, see MonitoringCoordinator, so that one event does not cause two notifications.
 */
class RecipeRunner(
    private val context: Context,
    private val db: AppDatabase,
    private val settings: DataPlanPreferences,
    private val installedGames: () -> Map<String, String> = { gamesOn(context) },
    private val screenIsOn: () -> Boolean = { context.getSystemService(PowerManager::class.java).isInteractive }
) {
    private val prefs = context.getSharedPreferences("omni_recipe_state", Context.MODE_PRIVATE)

    suspend fun run(sample: LiveSample, nowUtc: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()) {
        if (AutomationRulesEngine.globalKillSwitch) return
        val on = AutomationRulesEngine.getEnabledRecipeIds(context)
        val now = Instant.ofEpochMilli(nowUtc).atZone(zone)
        if ("hotspot_watch" in on) watchHotspot(sample, nowUtc) else prefs.edit().remove(HOTSPOT_SINCE).apply()
        if ("night_guard" in on) guardNight(now)
        if ("new_game_catch" in on) catchNewGames()
        if ("daily_checkin" in on) checkIn(sample, now)
    }

    private fun watchHotspot(sample: LiveSample, nowUtc: Long) {
        val since = prefs.getLong(HOTSPOT_SINCE, 0L)
        val isOn = sample.hotspot.isApEnabled ?: return
        val start = when {
            !isOn -> 0L
            since == 0L || since > nowUtc -> nowUtc
            else -> since
        }
        prefs.edit().putLong(HOTSPOT_SINCE, start).apply()
        val minutes = if (start == 0L) 0.0 else (nowUtc - start) / 60_000.0
        val rule = AlertRule("hotspot_watch", "hotspot_minutes", triggerAbove = 30.0, clearBelow = 0.0, cooldownMs = 0L)
        fires(rule, minutes, nowUtc) {
            val used = sample.hotspot.tetheringBytes24h?.let { " It used ${FormatUtils.formatBytes(it)} in the last 24 hours." }.orEmpty()
            post("hotspot_watch", "Hotspot still on", "Your hotspot has been on for ${minutes.toInt()} minutes.$used", "hotspot")
        }
    }

    private fun guardNight(now: ZonedDateTime) {
        val time = now.toLocalTime()
        val isNight = time >= LocalTime.of(22, 30) || time < LocalTime.of(6, 30)
        val rule = AlertRule("night_guard", "night_screen", triggerAbove = 1.0, clearBelow = 0.0, cooldownMs = 12 * 60 * 60_000L)
        // Stays active until morning, so turning the screen off and on does not repeat the reminder.
        val value = when {
            !isNight -> 0.0
            screenIsOn() -> 1.0
            else -> 0.5
        }
        fires(rule, value, now.toInstant().toEpochMilli()) {
            post("night_guard", "Time to wind down", "It is ${"%02d:%02d".format(time.hour, time.minute)}. Night Guard runs until 06:30.", "dashboard")
        }
    }

    private fun catchNewGames() {
        val games = installedGames()
        val known = prefs.getStringSet(KNOWN_GAMES, null)
        if (known == games.keys) return
        fun remember() = prefs.edit().putStringSet(KNOWN_GAMES, games.keys.toSet()).apply()
        if (known == null) return remember() // First run: everything installed so far counts as known.
        val added = games.filterKeys { it !in known }.values.sorted()
        if (added.isEmpty()) return remember()
        val told = post("new_game_${added.joinToString()}", "New game installed", "${added.joinToString()}. Review it in your Focus Pool.", "screen_time")
        if (told) remember()
    }

    private suspend fun checkIn(sample: LiveSample, now: ZonedDateTime) {
        val slot = listOf(LocalTime.of(21, 0), LocalTime.of(8, 30))
            .firstOrNull { now.toLocalTime() >= it && now.toLocalTime() < it.plusHours(2) } ?: return
        val key = "${now.toLocalDate()} $slot"
        if (prefs.getString(LAST_CHECK_IN, null) == key) return
        // Counting the day is work, and without notifications it would be repeated at every look.
        if (!OmniNotificationRouter.canShow(context, NotificationTier.P3_QUIET_DIGEST)) return
        val end = now.toInstant().toEpochMilli()
        val day = TimelineRepository(context, db, settings).queryBetween(end - 24 * 60 * 60_000L, end)
        val data = if (sample.network.hasUsagePermission) ", ${FormatUtils.formatBytes(sample.network.mobileBytes24h)} mobile data" else ""
        val told = post(
            "daily_checkin_$key",
            if (slot.hour < 12) "Morning check-in" else "Evening check-in",
            "Last 24 hours: ${day.screenUnlockCount} unlocks, ${day.notificationCount} notifications$data. " +
                "Battery ${sample.battery.levelPercent}%.",
            "timeline",
            NotificationTier.P3_QUIET_DIGEST
        )
        if (told) prefs.edit().putString(LAST_CHECK_IN, key).apply()
    }

    /** Runs [tell] when the rule fires. If nobody could see the message, the rule fires again at the next look. */
    private fun fires(rule: AlertRule, value: Double, nowUtc: Long, tell: () -> Boolean) {
        val state = RuleEvalState(prefs.getBoolean("${rule.id}_active", false), prefs.getLong("${rule.id}_fired", 0L))
        val result = AutomationRulesEngine.evaluate(rule, value, state, nowUtc)
        if (result.fired && !tell()) return
        if (result.nextState != state) {
            prefs.edit()
                .putBoolean("${rule.id}_active", result.nextState.active)
                .putLong("${rule.id}_fired", result.nextState.lastTriggeredUtc)
                .apply()
        }
    }

    /** False when notifications are off. */
    private fun post(
        key: String, title: String, body: String, route: String, tier: NotificationTier = NotificationTier.P2_HEADS_UP
    ): Boolean = OmniNotificationRouter.post(
        context, tier, dedupKey = key, title = title, body = body, targetRoute = route, cooldownMs = 0L
    ) != PostResult.BLOCKED

    companion object {
        private const val HOTSPOT_SINCE = "hotspot_since"
        private const val KNOWN_GAMES = "known_games"
        private const val LAST_CHECK_IN = "last_check_in"

        private fun gamesOn(context: Context): Map<String, String> {
            val pm = context.packageManager
            return pm.getInstalledApplications(0)
                .filter { it.category == ApplicationInfo.CATEGORY_GAME && it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
                .associate { it.packageName to pm.getApplicationLabel(it).toString() }
        }
    }
}
