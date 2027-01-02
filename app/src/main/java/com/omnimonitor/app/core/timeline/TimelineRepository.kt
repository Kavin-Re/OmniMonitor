package com.omnimonitor.app.core.timeline

import android.app.usage.UsageEvents
import android.content.Context
import android.content.pm.PackageManager
import com.omnimonitor.app.core.usage.UsageEventStream
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.NetworkSampleEntity
import com.omnimonitor.app.core.database.entity.NotificationRecordEntity
import com.omnimonitor.app.core.database.entity.ScreenEventEntity
import com.omnimonitor.app.core.database.entity.UsageEventEntity
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

data class TimelineEvent(
    val id: Long,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val eventType: String,
    val source: String,
    val confidence: Float?,
    val summary: String
)

data class BetweenWindowSummary(
    val startUtc: Long,
    val endUtc: Long,
    val events: List<TimelineEvent> = emptyList(),
    val batteryDeltaPercent: Int? = null,
    val batteryStartPercent: Int? = null,
    val batteryEndPercent: Int? = null,
    val distinctAppsOpened: List<String> = emptyList(),
    val screenUnlockCount: Int = 0,
    val notificationCount: Int = 0,
    val notificationsFollowedByUnlock: Int = 0,
    val hotspotEventsCount: Int = 0
)

class TimelineRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val prefs: DataPlanPreferences
) {
    private val timelineDao = db.timelineDao()
    private val sampleDao = db.sampleDao()
    private var lastBatteryEvent: String? = null

    fun observeRecentEvents(limit: Int = 100): Flow<List<TimelineEvent>> {
        return timelineDao.observeRecent(limit).map { rows ->
            rows.map { it.toDomain() }
        }
    }

    suspend fun recordBatterySample(
        levelPercent: Int,
        temperatureC: Float,
        voltageMv: Int,
        currentMicroAmps: Int?,
        statusLabel: String,
        isCharging: Boolean
    ) {
        val now = TimeUtils.nowUtcMs()
        val elapsed = TimeUtils.elapsedMs()
        val boot = TimeUtils.bootId()
        val safeCurrent = currentMicroAmps?.takeIf { it != Int.MIN_VALUE } ?: 0
        // P(W) = V(mV) * I(uA) / 10^9
        val powerWatts = (voltageMv.toDouble() * safeCurrent.toDouble() / 1_000_000_000.0).toFloat()

        val sample = BatterySampleEntity(
            timestampUtc = now,
            elapsedRealtimeMs = elapsed,
            bootId = boot,
            levelPercent = levelPercent,
            temperatureC = temperatureC,
            voltageMv = voltageMv,
            currentMicroAmps = safeCurrent,
            powerWatts = powerWatts,
            isCharging = isCharging,
            statusLabel = statusLabel
        )
        val event = DeviceEventEntity(
            timestampUtc = now,
            elapsedRealtimeMs = elapsed,
            bootId = boot,
            eventType = "BATTERY",
            source = "BatteryManager",
            sourceEventKey = null,
            confidence = 1.0f,
            summary = "Battery $levelPercent% ($statusLabel, ${String.format("%.1f", temperatureC)}°C)"
        )
        // The timeline shows changes. The samples themselves are in their own table.
        val state = "$levelPercent $statusLabel"
        if (state == lastBatteryEvent) {
            sampleDao.insertBatterySample(sample)
        } else {
            sampleDao.recordBatteryWithEvent(sample, event, timelineDao)
            lastBatteryEvent = state
        }
    }

    suspend fun recordNetworkSample(
        rxBytesPerSec: Long,
        txBytesPerSec: Long,
        wifiBytes24h: Long?,
        mobileBytes24h: Long?,
        tetheringBytes24h: Long?,
        activeTransport: String
    ) {
        val now = TimeUtils.nowUtcMs()
        sampleDao.insertNetworkSample(
            NetworkSampleEntity(
                timestampUtc = now,
                elapsedRealtimeMs = TimeUtils.elapsedMs(),
                bootId = TimeUtils.bootId(),
                rxBytesPerSec = rxBytesPerSec,
                txBytesPerSec = txBytesPerSec,
                wifiBytes24h = wifiBytes24h,
                mobileBytes24h = mobileBytes24h,
                tetheringBytes24h = tetheringBytes24h,
                activeTransport = activeTransport
            )
        )
    }

    suspend fun recordNetworkSwitch(previousTransport: String, newTransport: String) {
        val now = TimeUtils.nowUtcMs()
        val elapsed = TimeUtils.elapsedMs()
        val boot = TimeUtils.bootId()
        timelineDao.insertDeviceEvent(
            DeviceEventEntity(
                timestampUtc = now,
                elapsedRealtimeMs = elapsed,
                bootId = boot,
                eventType = "NETWORK_SWITCH",
                source = "ConnectivityManager",
                sourceEventKey = "net_switch_${boot}_${elapsed}",
                confidence = 1.0f,
                summary = "Network switched: $previousTransport → $newTransport"
            )
        )
    }

    suspend fun recordNotification(
        id: Int,
        packageName: String,
        category: String?,
        title: String?,
        timestampUtc: Long
    ) {
        val settings = prefs.settings.first()
        val storedTitle = if (settings.storeNotificationTitles) title else null
        val key = "notif_${packageName}_${id}_${timestampUtc}"
        sampleDao.insertNotificationRecord(
            NotificationRecordEntity(
                dedupKey = key,
                timestampUtc = timestampUtc,
                packageName = packageName,
                category = category,
                titleOptIn = storedTitle
            )
        )
        timelineDao.insertDeviceEvent(
            DeviceEventEntity(
                timestampUtc = timestampUtc,
                elapsedRealtimeMs = TimeUtils.elapsedMs(),
                bootId = TimeUtils.bootId(),
                eventType = "NOTIFICATION",
                source = "NotificationListener",
                sourceEventKey = key,
                confidence = 1.0f,
                summary = if (storedTitle != null) "$packageName: $storedTitle" else "Notification from $packageName"
            )
        )
    }

    /**
     * Ingests UsageEvents from the last saved checkpoint to preserve history beyond
     * Android's multi-day retention window.
     */
    suspend fun ingestUsageEventsSinceCheckpoint(): Int {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return 0

        val now = TimeUtils.nowUtcMs()
        val settings = prefs.settings.first()
        val boot = TimeUtils.bootId()
        val elapsed = TimeUtils.elapsedMs()
        val checkpoint = UsageCheckpoint.of(settings, now, elapsed, boot)

        val pm = context.packageManager
        val events = UsageEventStream.read(
            context, checkpoint.startUtc, now,
            setOf(
                UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.KEYGUARD_HIDDEN,
                UsageEvents.Event.SCREEN_INTERACTIVE, UsageEvents.Event.SCREEN_NON_INTERACTIVE
            )
        ) ?: return 0

        val usageList = mutableListOf<UsageEventEntity>()
        val screenList = mutableListOf<ScreenEventEntity>()
        val timelineList = mutableListOf<DeviceEventEntity>()
        val known = if (checkpoint.movedByMs == 0L) null else MovedEvents(
            sampleDao.usageBetween(checkpoint.oldStartUtc, checkpoint.oldEndUtc).map { Triple(it.eventCode, it.packageName, it.timestampUtc) } +
                sampleDao.screenBetween(checkpoint.oldStartUtc, checkpoint.oldEndUtc).map { Triple(screenCode(it.eventType), null, it.timestampUtc) }
        )

        for (event in events) {
            val ts = event.timestampMs
            val pkg = event.packageName.ifEmpty { "android" }
            val dedup = "${event.eventType}_${pkg}_${ts}"
            val isScreen = event.eventType != UsageEvents.Event.ACTIVITY_RESUMED
            if (known?.take(event.eventType, pkg.takeIf { !isScreen }, ts - checkpoint.movedByMs) == true) continue

            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    val label = resolveLabel(pm, pkg)
                    usageList += UsageEventEntity(
                        dedupKey = dedup,
                        timestampUtc = ts,
                        elapsedRealtimeMs = elapsed,
                        bootId = boot,
                        packageName = pkg,
                        appName = label,
                        eventCode = event.eventType,
                        eventLabel = "OPENED"
                    )
                    timelineList += DeviceEventEntity(
                        timestampUtc = ts,
                        elapsedRealtimeMs = elapsed,
                        bootId = boot,
                        eventType = "APP_USAGE",
                        source = "UsageEvents",
                        sourceEventKey = dedup,
                        confidence = 1.0f,
                        summary = "Opened $label"
                    )
                }
                UsageEvents.Event.KEYGUARD_HIDDEN,
                UsageEvents.Event.SCREEN_INTERACTIVE,
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    val label = when (event.eventType) {
                        UsageEvents.Event.KEYGUARD_HIDDEN -> "UNLOCK"
                        UsageEvents.Event.SCREEN_INTERACTIVE -> "SCREEN_ON"
                        else -> "SCREEN_OFF"
                    }
                    screenList += ScreenEventEntity(
                        dedupKey = dedup,
                        timestampUtc = ts,
                        elapsedRealtimeMs = elapsed,
                        bootId = boot,
                        eventType = label
                    )
                    timelineList += DeviceEventEntity(
                        timestampUtc = ts,
                        elapsedRealtimeMs = elapsed,
                        bootId = boot,
                        eventType = "SCREEN",
                        source = "UsageEvents",
                        sourceEventKey = dedup,
                        confidence = 1.0f,
                        summary = "Device $label"
                    )
                }
            }
        }

        sampleDao.recordUsageBatchWithEvents(usageList, screenList, timelineList, timelineDao)
        prefs.setUsageCheckpoint(now, elapsed, boot)
        return timelineList.size
    }

    private fun screenCode(label: String) = when (label) {
        "UNLOCK" -> UsageEvents.Event.KEYGUARD_HIDDEN
        "SCREEN_ON" -> UsageEvents.Event.SCREEN_INTERACTIVE
        else -> UsageEvents.Event.SCREEN_NON_INTERACTIVE
    }

    suspend fun queryBetween(startUtc: Long, endUtc: Long): BetweenWindowSummary {
        val events = timelineDao.queryBetween(startUtc, endUtc).map { it.toDomain() }
        val battery = sampleDao.batteryBetween(startUtc, endUtc)
        val usage = sampleDao.usageBetween(startUtc, endUtc)
        val screen = sampleDao.screenBetween(startUtc, endUtc)
        val notifs = sampleDao.notificationsBetween(startUtc, endUtc)

        val battStart = battery.firstOrNull()?.levelPercent
        val battEnd = battery.lastOrNull()?.levelPercent
        val battDelta = if (battStart != null && battEnd != null) battEnd - battStart else null

        val unlockTimestamps = screen.filter { it.eventType == "UNLOCK" }.map { it.timestampUtc }
        val correlatedUnlocks = countNotificationsFollowedByUnlock(
            notifs.map { it.timestampUtc },
            unlockTimestamps
        )

        return BetweenWindowSummary(
            startUtc = startUtc,
            endUtc = endUtc,
            events = events,
            batteryDeltaPercent = battDelta,
            batteryStartPercent = battStart,
            batteryEndPercent = battEnd,
            distinctAppsOpened = usage.map { it.appName }.distinct(),
            screenUnlockCount = unlockTimestamps.size,
            notificationCount = notifs.size,
            notificationsFollowedByUnlock = correlatedUnlocks,
            hotspotEventsCount = events.count { it.eventType == "HOTSPOT" }
        )
    }

    /** Events of a window that are older than [beforeUtc] and [beforeId], newest first. */
    suspend fun olderEvents(startUtc: Long, beforeUtc: Long, beforeId: Long, limit: Int): List<TimelineEvent> =
        timelineDao.queryOlder(startUtc, beforeUtc, beforeId, limit).map { it.toDomain() }

    companion object {
        fun countNotificationsFollowedByUnlock(
            notificationTimestampsUtc: List<Long>,
            unlockTimestampsUtc: List<Long>,
            windowMs: Long = 120_000L
        ): Int {
            if (notificationTimestampsUtc.isEmpty() || unlockTimestampsUtc.isEmpty()) return 0
            return notificationTimestampsUtc.count { nTs ->
                unlockTimestampsUtc.any { uTs -> uTs in nTs..(nTs + windowMs) }
            }
        }
    }

    private fun resolveLabel(pm: PackageManager, pkg: String): String {
        return try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun DeviceEventEntity.toDomain() = TimelineEvent(
        id = id,
        timestampUtc = timestampUtc,
        elapsedRealtimeMs = elapsedRealtimeMs,
        bootId = bootId,
        eventType = eventType,
        source = source,
        confidence = confidence,
        summary = summary
    )
}
