package com.omnimonitor.app.telemetry.notifications

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimelineRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class NotificationEvent(
    val id: Int,
    val packageName: String,
    val title: String,
    val text: String,
    val timestampMs: Long
)

object NotificationHistoryStore {
    private val _events = MutableStateFlow<List<NotificationEvent>>(emptyList())
    val events: StateFlow<List<NotificationEvent>> = _events.asStateFlow()

    fun record(event: NotificationEvent) {
        _events.update { list -> (listOf(event) + list).take(200) }
    }
}

class NotificationHistoryService : NotificationListenerService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { DataPlanPreferences(applicationContext) }
    private val timelineRepo by lazy {
        TimelineRepository(
            applicationContext,
            AppDatabase.getInstance(applicationContext),
            prefs
        )
    }

    private val duplicates = NotificationDuplicateFilter()

    @Volatile
    private var storeTitles: Boolean = false

    override fun onCreate() {
        super.onCreate()
        serviceScope.launch {
            prefs.settings.collect { settings ->
                storeTitles = settings.storeNotificationTitles
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        applySnoozesToActive()
    }

    private fun applySnoozesToActive() {
        val pkgs = NotificationSnoozeRegistry.snoozedPackages
        if (pkgs.isEmpty()) return
        runCatching {
            activeNotifications?.forEach { sbn ->
                if (sbn.packageName in pkgs) {
                    snoozeNotification(sbn.key, NotificationSnoozeRegistry.snoozeDurationMs)
                }
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == applicationContext.packageName) return
        if (sbn.packageName in NotificationSnoozeRegistry.snoozedPackages) {
            runCatching { snoozeNotification(sbn.key, NotificationSnoozeRegistry.snoozeDurationMs) }
        }
        val extras = sbn.notification.extras
        if (!duplicates.isNew(sbn)) return
        val allowText = storeTitles
        val title = if (allowText) extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty() else ""
        val text = if (allowText) extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().take(120) else ""
        NotificationHistoryStore.record(
            NotificationEvent(
                id = sbn.id,
                packageName = sbn.packageName,
                title = title.ifBlank { sbn.packageName },
                text = text,
                timestampMs = sbn.postTime
            )
        )

        serviceScope.launch {
            timelineRepo.recordNotification(
                id = sbn.id,
                packageName = sbn.packageName,
                category = sbn.notification.category,
                title = if (allowText) title.ifBlank { null } else null,
                timestampUtc = sbn.postTime
            )
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.let { duplicates.onRemoved(it.key) }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
