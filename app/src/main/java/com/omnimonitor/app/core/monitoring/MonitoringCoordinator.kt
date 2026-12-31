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
    private val db: AppDatabase
) {
    private var activeHotspotSessionId: Long? = null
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
        val prev = lastHotspotState
        if (prev == current) return
        lastHotspotState = current
        // Avoid recording a spurious "Hotspot turned OFF" event on initial startup when AP is already off.
        if (prev == null && !current) return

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
                    tetheringBytesDelta = snapshot.tetheringBytes24h,
                    stateLabel = "ACTIVE"
                )
            )
            activeHotspotSessionId = id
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
                sampleDao.closeHotspotSession(id, now, "STOPPED", snapshot.tetheringBytes24h)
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
    }

    fun checkBatteryHealthAlert(levelPercent: Int, isCharging: Boolean) {
        if (!isCharging) {
            notified80PercentCharge = false
            return
        }
        if (levelPercent >= 80 && !notified80PercentCharge) {
            notified80PercentCharge = true
            OmniNotificationRouter.post(
                context = context,
                tier = NotificationTier.P2_HEADS_UP,
                notificationId = 9001,
                dedupKey = "battery_80",
                title = "Battery at $levelPercent%",
                body = "Unplugging at 80% reduces long-term battery wear.",
                targetRoute = "battery"
            )
        }
    }

    suspend fun checkDataPlanAlerts(usage: PlanUsage) {
        val mobileBytes = usage.mobileBytes ?: return
        val plan = prefs.settings.first()
        val percent = DataPlan.percentUsed(mobileBytes, plan)
        val dataSaver = "data_saver" in AutomationRulesEngine.getEnabledRecipeIds(context) && !AutomationRulesEngine.globalKillSwitch
        val threshold = DataPlan.warningDue(percent, plan, usage.cycleStart, plan.warnAt80Percent || dataSaver) ?: return
        prefs.setLastWarned(threshold, usage.cycleStart.toString())
        val used = "You have used $percent% of your ${plan.mobileQuotaMb} MB for this billing cycle."
        OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P2_HEADS_UP,
            notificationId = 9002,
            dedupKey = "data_plan_${usage.cycleStart}_${plan.mobileQuotaMb}_$threshold",
            title = if (threshold == 100) "Mobile data limit reached" else "Mobile data at $percent%",
            body = if (dataSaver) "$used Tap to choose which apps may use mobile data." else used,
            targetRoute = if (dataSaver) "firewall" else "dataplan"
        )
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

    private fun bytesSince(networkType: Int, startMs: Long): Long? {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return null
        return runCatching {
            val stats = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val bucket = stats.querySummaryForDevice(networkType, null, startMs, System.currentTimeMillis())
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

    fun queryTetheringBytes24h(): Long? {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return null
        return try {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val end = System.currentTimeMillis()
            val start = end - 24L * 60 * 60 * 1000L
            @Suppress("DEPRECATION")
            val stats = nsm.querySummary(ConnectivityManager.TYPE_MOBILE, null, start, end)
            var total = 0L
            var found = false
            try {
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    if (bucket.uid == NetworkStats.Bucket.UID_TETHERING) {
                        found = true
                        total += bucket.rxBytes + bucket.txBytes
                    }
                }
            } finally {
                stats.close()
            }
            if (found) total else null
        } catch (_: Exception) {
            null
        }
    }
}
