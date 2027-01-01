package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/**
 * The one time zone of all limits and schedules. A journey changes the phone's clock, but not this zone: the owner is
 * asked once, and a new zone starts with the next daily reset.
 */
object GuardZone {
    private const val PREFS = "omnimonitor_lock_state"
    private const val KEY_ZONE = "guard_zone_id"
    private const val KEY_NEXT = "guard_zone_next"
    private const val KEY_NEXT_FROM = "guard_zone_next_from"
    private const val KEY_KEPT = "guard_zone_kept"

    /** A new day that is almost over does not bring a second budget. */
    private val SHORT_DAY_MS = Duration.ofHours(12).toMillis()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun id(context: Context): String = prefs(context).getString(KEY_ZONE, null) ?: ZoneId.systemDefault().id

    /** The zone the owner said yes to, until it is in use. */
    fun planned(context: Context): String? = prefs(context).getString(KEY_NEXT, null)

    /** The phone's zone when the owner still has to decide about it, otherwise null. */
    fun question(context: Context, phone: ZoneId = ZoneId.systemDefault()): ZoneId? {
        val prefs = prefs(context)
        val current = prefs.getString(KEY_ZONE, null) ?: return null
        val settled = listOfNotNull(current, prefs.getString(KEY_NEXT, null), prefs.getString(KEY_KEPT, null))
        return phone.takeIf { settled.none { sameClock(it, phone) } }
    }

    /** Call only after the owner's credential check. */
    suspend fun use(context: Context, zone: ZoneId, nowUtc: Long) {
        val rule = AppDatabase.getInstance(context).lockDao().getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
        val from = LockPolicyEngine.nextResetUtcMs(nowUtc, id(context), rule?.resetHour ?: 4)
        prefs(context).edit().putString(KEY_NEXT, zone.id).putLong(KEY_NEXT_FROM, from).remove(KEY_KEPT).commit()
    }

    /** Keeps the present zone and does not ask about [zone] again. Call only after the owner's credential check. */
    fun keep(context: Context, zone: ZoneId) {
        prefs(context).edit().putString(KEY_KEPT, zone.id).remove(KEY_NEXT).remove(KEY_NEXT_FROM).commit()
    }

    /** After a restore the zone comes from the restored limits. */
    fun forget(context: Context) {
        prefs(context).edit().remove(KEY_ZONE).remove(KEY_NEXT).remove(KEY_NEXT_FROM).remove(KEY_KEPT).commit()
    }

    /** Runs before each tick reads the limits. Gives all limits one zone, and changes it when the time has come. */
    suspend fun reconcile(context: Context, nowUtc: Long) {
        val prefs = prefs(context)
        if (prefs.getString(KEY_ZONE, null) == null) {
            val rules = AppDatabase.getInstance(context).lockDao().getAllRules()
            val zone = (rules.firstOrNull { it.ruleId == GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID } ?: rules.firstOrNull())?.zoneId
            if (rules.any { it.zoneId != zone }) move(context, requireNotNull(zone), nowUtc)
            prefs.edit().putString(KEY_ZONE, zone ?: ZoneId.systemDefault().id).commit()
            GameLockoutCoordinator.loadPersistedState(context)
        }
        val next = prefs.getString(KEY_NEXT, null) ?: return
        val from = prefs.getLong(KEY_NEXT_FROM, 0L)
        if (nowUtc < from) return
        move(context, next, from)
        prefs.edit().putString(KEY_ZONE, next).remove(KEY_NEXT).remove(KEY_NEXT_FROM).commit()
        GameLockoutCoordinator.loadPersistedState(context)
    }

    /**
     * [atUtc] is a reset in the old zone. West of it the new zone's day may end a few hours later, and then that day
     * starts with the minutes already used, so nobody gets two budgets in one day.
     */
    private suspend fun move(context: Context, zone: String, atUtc: Long) {
        val db = AppDatabase.getInstance(context)
        val dao = db.lockDao()
        UsageAccumulator.flush(dao)
        for (rule in dao.getAllRules().filter { it.zoneId != zone }) {
            val moved = rule.copy(zoneId = zone)
            val oldKey = LockPolicyEngine.computeCycleKey(atUtc - 1L, rule.zoneId, rule.resetHour)
            val newKey = LockPolicyEngine.computeCycleKey(atUtc, zone, rule.resetHour)
            val newDayLeftMs = LockPolicyEngine.nextResetUtcMs(atUtc, zone, rule.resetHour) - atUtc
            if (newDayLeftMs < SHORT_DAY_MS && dao.getPoolUsage(rule.ruleId, newKey) == null) {
                dao.getPoolUsage(rule.ruleId, oldKey)?.let { dao.upsertPoolUsage(it.copy(cycleKey = newKey)) }
            }
            dao.upsertRule(moved)
            val at = Instant.ofEpochMilli(atUtc)
            val shiftMs = (offsetSeconds(rule.zoneId, at) - offsetSeconds(zone, at)) * 1000L
            db.grantDao().moveDays(rule.ruleId, "_${rule.zoneId}", "_$zone", shiftMs)
        }
    }

    private fun offsetSeconds(zone: String, at: Instant): Int =
        runCatching { ZoneId.of(zone) }.getOrElse { ZoneId.of("UTC") }.rules.getOffset(at).totalSeconds

    private fun sameClock(a: String, b: ZoneId): Boolean = a == b.id || runCatching { ZoneId.of(a).rules == b.rules }.getOrDefault(false)

    fun name(zone: ZoneId): String = zone.getDisplayName(TextStyle.FULL, Locale.getDefault()) + " (${zone.id})"

    /** One notice for each new zone. The question itself is on the Overview, behind the PIN. */
    suspend fun onPhoneZoneChanged(context: Context, nowUtc: Long) {
        reconcile(context, nowUtc)
        val zone = question(context) ?: return
        if (AppDatabase.getInstance(context).lockDao().getEnabledRules().isEmpty()) return
        OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P2_HEADS_UP,
            dedupKey = "guard_zone_${zone.id}",
            title = "You are in a new time zone",
            body = "Limits and Night Quiet still follow ${id(context)}. Open OmniGuard to change that.",
            targetRoute = "lockout"
        )
    }
}
