package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniAlerts
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** [webFilterOnly]: apps were still limited, but web games and videos inside other apps were not. */
data class ProtectionGap(val fromUtc: Long, val toUtc: Long, val webFilterOnly: Boolean = false) {
    fun describe(zone: ZoneId = ZoneId.systemDefault()): String {
        val time = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
        val day = DateTimeFormatter.ofPattern("d MMM ").withZone(zone)
        val from = Instant.ofEpochMilli(fromUtc)
        if (webFilterOnly) return "The web filter was turned off on ${day.format(from)}at ${time.format(from)}"
        val to = Instant.ofEpochMilli(toUtc)
        val endDay = if (day.format(from) == day.format(to)) "" else day.format(to)
        return "Protection was off from ${day.format(from)}${time.format(from)} to $endDay${time.format(to)}"
    }
}

/**
 * Notes when enforcement last ran, and finds the times it should have run but did not.
 * It compares uptime, which stands still while the phone sleeps, so a night on the table is not a gap.
 */
object ProtectionHeartbeat {
    private const val PREFS = "omni_heartbeat"
    private const val GAP_MS = 5 * 60_000L
    /** So long after an update the restart belongs to the update. Android then may start the app only when it is opened. */
    private const val UPDATE_GRACE_MS = 30 * 60_000L
    private const val SAVE_EVERY_MS = 30_000L

    @Volatile private var lastTickUptime = 0L
    @Volatile private var savedUptime = -SAVE_EVERY_MS

    fun ageMs(uptimeMs: Long = SystemClock.uptimeMillis()): Long =
        if (lastTickUptime == 0L) Long.MAX_VALUE else (uptimeMs - lastTickUptime).coerceAtLeast(0L)

    /** Called on every tick and when the phone has started. Returns the gap that just ended, if there was one. */
    @Synchronized
    fun beat(
        context: Context,
        nowUtc: Long = System.currentTimeMillis(),
        uptimeMs: Long = SystemClock.uptimeMillis(),
        elapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0),
        updatedUtc: Long = lastUpdateUtc(context)
    ): ProtectionGap? {
        lastTickUptime = uptimeMs
        if (uptimeMs - savedUptime in 0 until SAVE_EVERY_MS) return null
        savedUptime = uptimeMs
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previousUtc = prefs.getLong("utc", 0L)
        val sameBoot = prefs.getInt("boot", -1) == bootCount
        val awakeWithoutTick = if (sameBoot) uptimeMs - prefs.getLong("uptime", 0L) else uptimeMs
        prefs.edit().putLong("utc", nowUtc).putLong("uptime", uptimeMs).putInt("boot", bootCount).apply()
        if (previousUtc == 0L || awakeWithoutTick < GAP_MS) return null
        val from = if (sameBoot) previousUtc else maxOf(previousUtc, nowUtc - elapsedMs)
        if (updatedUtc in previousUtc..nowUtc && nowUtc - updatedUtc <= UPDATE_GRACE_MS) {
            // Installing an update always stops the app. Only a time without protection before that is worth a warning.
            val awakeBeforeUpdate = awakeWithoutTick - (nowUtc - updatedUtc)
            return if (awakeBeforeUpdate >= GAP_MS && from < updatedUtc) ProtectionGap(from, updatedUtc) else null
        }
        return if (from < nowUtc) ProtectionGap(from, nowUtc) else null
    }

    private fun lastUpdateUtc(context: Context): Long =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)

    /** Writes the gap down, shows it here and queues it for the parent's phone. */
    suspend fun report(context: Context, gap: ProtectionGap) {
        logGap(context, gap)
        SetupProgress.onGuardWasStopped(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("gap_from", gap.fromUtc).putLong("gap_to", gap.toUtc).apply()
        OmniAlerts.post(
            context = context,
            tier = NotificationTier.P2_HEADS_UP,
            dedupKey = "protection_gap_${gap.fromUtc}",
            title = "OmniGuard was not running",
            body = gap.describe() + ". Check its battery settings." +
                if (AdvancedProtection.blocksWatcher(context)) " " + AdvancedProtection.WHY_WATCHER_IS_OFF else "",
            targetRoute = "lockout"
        )
        tellParent(context, gap)
    }

    /** Only a child's phone has a parent to tell. */
    suspend fun tellParent(context: Context, gap: ProtectionGap) {
        if (ParentCommandEngine.getRole(context) != DeviceRole.CHILD_MANAGED) return
        val secret = ParentCommandEngine.getPairedSecretBase32(context)?.let(TotpEngine::decodeBase32) ?: return
        FamilyOutbox.enqueue(context, ParentCommandEngine.signProtectionGap(secret, ChildPhone.ownSenderId(context), gap))
    }

    /** The last gap on this phone, until the owner says it is dealt with. */
    fun openGap(context: Context): ProtectionGap? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val to = prefs.getLong("gap_to", 0L)
        return if (to == 0L) null else ProtectionGap(prefs.getLong("gap_from", 0L), to)
    }

    fun dismissGap(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("gap_from").remove("gap_to").apply()
    }

    suspend fun logGap(context: Context, gap: ProtectionGap, source: String = "this phone") {
        AppDatabase.getInstance(context).lockDao().insertLockEvent(
            LockEventEntity(
                timestampUtc = gap.toUtc, elapsedRealtimeMs = SystemClock.elapsedRealtime(), bootId = "runtime",
                ruleId = null, packageName = null, userSerial = null, eventType = "PROTECTION_GAP",
                detail = "${gap.describe()} ($source)", metadataJson = null
            )
        )
    }

    internal fun resetForTest() {
        lastTickUptime = 0L
        savedUptime = -SAVE_EVERY_MS
    }
}
