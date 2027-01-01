package com.omnimonitor.app.core.monitoring

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimeUtils
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.notifications.PostResult
import com.omnimonitor.app.core.rules.AutomationRulesEngine
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Method

data class HotspotSnapshot(
    val isApEnabled: Boolean? = null,
    val apDetectionSource: String = "Unavailable",
    val tetheringBytes24h: Long? = null,
    val tetheringAvailable: Boolean = false
)

class MonitoringCoordinator(
    private val context: Context,
    private val prefs: DataPlanPreferences,
    private val db: AppDatabase,
    private val tetheringSince: (Long) -> Long? = { tetheringBytesSince(context, it) }
) {
    private var activeHotspotSessionId: Long? = null
    private val hotspotStart = context.getSharedPreferences("hotspot_session", Context.MODE_PRIVATE)
    private var lastHotspotState: Boolean? = null
    private var notified80PercentCharge: Boolean = false

    fun hotspotSnapshot(tetheringBytes24h: Long?): HotspotSnapshot {
        val apEnabled = readWifiApEnabled()
        return HotspotSnapshot(
            isApEnabled = apEnabled,
            apDetectionSource = if (apEnabled != null) "WifiManager.isWifiApEnabled" else "OEM Restricted",
            tetheringBytes24h = tetheringBytes24h,
            tetheringAvailable = tetheringBytes24h != null
        )
    }

    suspend fun syncHotspotSessionIfChanged(snapshot: HotspotSnapshot) {
        val current = snapshot.isApEnabled ?: return
        if (lastHotspotState == current) return
        if (lastHotspotState == null) {
            // The app may have been closed while the hotspot was on.
            activeHotspotSessionId = db.sampleDao().openHotspotSession(TimeUtils.bootId())?.id
            db.sampleDao().closeInterruptedHotspotSessions(activeHotspotSessionId)
            if (current == (activeHotspotSessionId != null)) {
                lastHotspotState = current
                return
            }
        }

        val now = TimeUtils.nowUtcMs()
        val elapsed = TimeUtils.elapsedMs()
        val boot = TimeUtils.bootId()
        val sampleDao = db.sampleDao()

        if (current) {
            val id = sampleDao.insertHotspotSession(
                HotspotSessionEntity(
                    startTimestampUtc = now,
                    startElapsedMs = elapsed,
                    bootId = boot,
                    detectionSource = snapshot.apDetectionSource,
                    confidence = 0.85f,
                    stateLabel = "ACTIVE"
                )
            )
            activeHotspotSessionId = id
            rememberTetheringAtStart(id, now)
            db.timelineDao().insertDeviceEvent(
                DeviceEventEntity(
                    timestampUtc = now,
                    elapsedRealtimeMs = elapsed,
                    bootId = boot,
                    eventType = "HOTSPOT",
                    source = snapshot.apDetectionSource,
                    sourceEventKey = "hotspot_on_${boot}_$elapsed",
                    confidence = 0.85f,
                    summary = "Hotspot turned ON"
                )
            )
        } else {
            activeHotspotSessionId?.let { id ->
                sampleDao.closeHotspotSession(id, now, HotspotSessionEntity.ENDED, tetheringOf(id))
                activeHotspotSessionId = null
            }
            db.timelineDao().insertDeviceEvent(
                DeviceEventEntity(
                    timestampUtc = now,
                    elapsedRealtimeMs = elapsed,
                    bootId = boot,
                    eventType = "HOTSPOT",
                    source = snapshot.apDetectionSource,
                    sourceEventKey = "hotspot_off_${boot}_$elapsed",
                    confidence = 0.85f,
                    summary = "Hotspot turned OFF"
                )
            )
        }
        lastHotspotState = current
    }

    /** Android keeps traffic in long blocks. Both readings start at the same time, so their difference is the session. */
    private fun rememberTetheringAtStart(sessionId: Long, now: Long) {
        val since = now - 24L * 60 * 60 * 1000L
        val before = runCatching { tetheringSince(since) ?: 0L }
        hotspotStart.edit().clear().apply {
            before.onSuccess { putLong("id", sessionId).putLong("since", since).putLong("bytes", it) }
        }.apply()
    }

    private fun tetheringOf(sessionId: Long): Long? {
        if (hotspotStart.getLong("id", -1L) != sessionId) return null
        val total = runCatching { tetheringSince(hotspotStart.getLong("since", 0L)) }.getOrNull() ?: return null
        return (total - hotspotStart.getLong("bytes", 0L)).coerceAtLeast(0L)
    }

    fun checkBatteryHealthAlert(levelPercent: Int, isPlugged: Boolean) {
        // Battery protection switches charging on and off near 80%, which is not a new charge.
        if (!isPlugged || levelPercent < 75) {
            notified80PercentCharge = false
            return
        }
        if (levelPercent >= 80 && !notified80PercentCharge) {
            val result = OmniNotificationRouter.post(
                context = context,
                tier = NotificationTier.P2_HEADS_UP,
                notificationId = 9001,
                dedupKey = "battery_80",
                title = "Battery at $levelPercent%",
                body = "Unplugging at 80% reduces long-term battery wear.",
                targetRoute = "battery"
            )
            notified80PercentCharge = result != PostResult.BLOCKED
        }
    }

    suspend fun checkDataPlanAlerts(usage: PlanUsage) {
        val mobileBytes = usage.mobileBytes ?: return
        val plan = prefs.settings.first()
        val percent = DataPlan.percentUsed(mobileBytes, plan)
        val dataSaver = "data_saver" in AutomationRulesEngine.getEnabledRecipeIds(context) && !AutomationRulesEngine.globalKillSwitch
        val threshold = DataPlan.warningDue(percent, plan, usage.cycleStart, plan.warnAt80Percent || dataSaver) ?: return
        val used = "You have used $percent% of your ${plan.mobileQuotaMb} MB for this billing cycle."
        val result = OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P2_HEADS_UP,
            notificationId = 9002,
            dedupKey = "data_plan_${usage.cycleStart}_${plan.mobileQuotaMb}_$threshold",
            title = if (threshold == 100) "Mobile data limit reached" else "Mobile data at $percent%",
            body = if (dataSaver) "$used Tap to choose which apps may use mobile data." else used,
            targetRoute = if (dataSaver) "firewall" else "dataplan"
        )
        // Blocked: nobody was warned, so the warning stays due until notifications are on.
        if (result != PostResult.BLOCKED) prefs.setLastWarned(threshold, usage.cycleStart.toString())
    }

    fun queryPlanUsage(now: ZonedDateTime = ZonedDateTime.now()): PlanUsage {
        val start = DataPlan.cycleStart(now, runBlocking { prefs.settings.first() }.billingCycleStartDay)
        val startMs = start.atStartOfDay(now.zone).toInstant().toEpochMilli()
        @Suppress("DEPRECATION")
        return PlanUsage(
            cycleStart = start,
            mobileBytes = bytesSince(ConnectivityManager.TYPE_MOBILE, startMs),
            wifiBytes = bytesSince(ConnectivityManager.TYPE_WIFI, startMs)
        )
    }

    /** One question to Android per day that is over, so not for every sample. */
    fun queryDailyMobileUse(now: ZonedDateTime = ZonedDateTime.now()): com.omnimonitor.app.feature.dataplan.DailyMobileUse? {
        val start = DataPlan.cycleStart(now, runBlocking { prefs.settings.first() }.billingCycleStartDay)
        val days = generateSequence(start) { it.plusDays(1) }.takeWhile { it < now.toLocalDate() }
        fun startOf(day: java.time.LocalDate) = day.atStartOfDay(now.zone).toInstant().toEpochMilli()
        @Suppress("DEPRECATION")
        val bytes = days.map { bytesSince(ConnectivityManager.TYPE_MOBILE, startOf(it), startOf(it.plusDays(1))) }.toList()
        // A day that could not be read must not count as a day without data.
        if (bytes.any { it == null }) return null
        return com.omnimonitor.app.feature.dataplan.DailyMobileUse(start, bytes.filterNotNull())
    }

    private fun bytesSince(networkType: Int, startMs: Long, endMs: Long = System.currentTimeMillis()): Long? {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return null
        return runCatching {
            val stats = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val bucket = stats.querySummaryForDevice(networkType, null, startMs, endMs)
            bucket.rxBytes + bucket.txBytes
        }.getOrNull()
    }

    private fun readWifiApEnabled(): Boolean? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val method: Method = wm.javaClass.getDeclaredMethod("isWifiApEnabled")
            method.isAccessible = true
            method.invoke(wm) as? Boolean
        } catch (_: Exception) {
            null
        }
    }

    fun queryTetheringBytes24h(): Long? =
        runCatching { tetheringSince(System.currentTimeMillis() - 24L * 60 * 60 * 1000L) }.getOrNull()

    companion object {
        /** Null when this phone reports no hotspot traffic. Throws without usage access. */
        private fun tetheringBytesSince(context: Context, startMs: Long): Long? {
            check(PermissionChecker.hasUsageStatsPermission(context)) { "No usage access" }
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            @Suppress("DEPRECATION")
            val stats = nsm.querySummary(ConnectivityManager.TYPE_MOBILE, null, startMs, System.currentTimeMillis())
            var total: Long? = null
            try {
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    if (bucket.uid == NetworkStats.Bucket.UID_TETHERING) total = (total ?: 0L) + bucket.rxBytes + bucket.txBytes
                }
            } finally {
                stats.close()
            }
            return total
        }
    }
}
