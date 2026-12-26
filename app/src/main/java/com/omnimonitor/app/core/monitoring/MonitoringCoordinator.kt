package com.omnimonitor.app.core.monitoring

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import androidx.core.app.NotificationCompat
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimeUtils
import com.omnimonitor.app.core.timeline.TimelineRepository
import kotlinx.coroutines.flow.first
import java.lang.reflect.Method

data class HotspotSnapshot(
    val isApEnabled: Boolean? = null,
    val apDetectionSource: String = "Unavailable",
    val tetheringBytes24h: Long? = null,
    val tetheringAvailable: Boolean = false
)

class MonitoringCoordinator(
    private val context: Context,
    private val db: AppDatabase,
    private val prefs: DataPlanPreferences,
    private val timelineRepo: TimelineRepository
) {
    companion object {
        @Volatile private var activeHotspotSessionId: Long? = null
        @Volatile private var lastHotspotState: Boolean? = null
        @Volatile private var notified80PercentCharge: Boolean = false
    }

    fun sampleHotspotStateAndAccounting(): HotspotSnapshot {
        val apEnabled = readWifiApEnabled()
        val tetherBytes = queryTetheringBytes24h()
        return HotspotSnapshot(
            isApEnabled = apEnabled,
            apDetectionSource = if (apEnabled != null) "WifiManager.isWifiApEnabled" else "OEM Restricted",
            tetheringBytes24h = tetherBytes,
            tetheringAvailable = tetherBytes != null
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
            postQuotaNotification(
                title = "Battery Reached $levelPercent%",
                message = "Consider unplugging at 80% to reduce long-term battery wear.",
                notifId = 9001
            )
        }
    }

    suspend fun checkDataPlanAlerts(mobileBytesUsed24h: Long) {
        val plan = prefs.settings.first()
        val quotaBytes = plan.mobileQuotaMb * 1024L * 1024L
        if (quotaBytes <= 0L) return
        val cycleUsed = queryMobileBytesSinceCycleStart(plan.billingCycleStartDay) ?: mobileBytesUsed24h
        val pct = ((cycleUsed * 100L) / quotaBytes).toInt()

        if (pct >= 100 && plan.warnAt100Percent && plan.lastWarnedCyclePercent < 100) {
            postQuotaNotification("Mobile Data Limit Reached (100%)", "You have reached your ${plan.mobileQuotaMb} MB cycle quota.", notifId = 9002)
            prefs.setLastWarnedPercent(100)
        } else if (pct >= 80 && plan.warnAt80Percent && plan.lastWarnedCyclePercent < 80) {
            postQuotaNotification("Mobile Data Warning (80%)", "You have used $pct% of your ${plan.mobileQuotaMb} MB cycle quota.", notifId = 9002)
            prefs.setLastWarnedPercent(80)
        }
    }

    private fun queryMobileBytesSinceCycleStart(cycleDay: Int): Long? {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return null
        return try {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager ?: return null
            val now = java.time.ZonedDateTime.now()
            val safeDay = cycleDay.coerceIn(1, 28)
            val startZdt = if (now.dayOfMonth >= safeDay) {
                now.withDayOfMonth(safeDay).toLocalDate().atStartOfDay(now.zone)
            } else {
                now.minusMonths(1).withDayOfMonth(safeDay).toLocalDate().atStartOfDay(now.zone)
            }
            @Suppress("DEPRECATION")
            val bucket = nsm.querySummaryForDevice(ConnectivityManager.TYPE_MOBILE, null, startZdt.toInstant().toEpochMilli(), System.currentTimeMillis())
            bucket.rxBytes + bucket.txBytes
        } catch (_: Exception) {
            null
        }
    }

    private fun postQuotaNotification(title: String, message: String, notifId: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channelId = "omnimonitor_alerts"
        val channel = NotificationChannel(channelId, "Data Plan Alerts", NotificationManager.IMPORTANCE_DEFAULT)
        nm.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        nm.notify(notifId, notification)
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

    private fun queryTetheringBytes24h(): Long? {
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
