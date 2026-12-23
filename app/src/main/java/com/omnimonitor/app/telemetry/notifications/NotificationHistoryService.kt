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

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        NotificationHistoryStore.record(
            NotificationEvent(
                id = sbn.id,
                packageName = sbn.packageName,
                title = title.ifBlank { sbn.packageName },
                text = text,
                timestampMs = sbn.postTime
            )
        )

        val repo = TimelineRepository(
            applicationContext,
            AppDatabase.getInstance(applicationContext),
            DataPlanPreferences(applicationContext)
        )
        serviceScope.launch {
            repo.recordNotification(
                id = sbn.id,
                packageName = sbn.packageName,
                category = sbn.notification.category,
                title = title.ifBlank { null },
                timestampUtc = sbn.postTime
            )
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
