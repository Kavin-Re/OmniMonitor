package com.omnimonitor.app.core.monitoring

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.TimelineNoteEntity
import com.omnimonitor.app.core.timeline.TimeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Quick Settings Tile that drops a timestamped "Marked Moment" directly into Between X & Y.
 */
class MarkMomentTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = "Mark Moment"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = "Log timeline note"
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val now = TimeUtils.nowUtcMs()
                val elapsed = TimeUtils.elapsedMs()
                val boot = TimeUtils.bootId()
                val db = AppDatabase.getInstance(appCtx)
                db.sprint0Dao().insertTimelineNote(TimelineNoteEntity(timestampUtc = now, noteText = "Marked Moment (QS Tile)"))
                db.timelineDao().insertDeviceEvent(
                    DeviceEventEntity(
                        timestampUtc = now,
                        elapsedRealtimeMs = elapsed,
                        bootId = boot,
                        eventType = "NOTE",
                        source = "QS Tile",
                        sourceEventKey = "qs_mark_${boot}_$elapsed",
                        confidence = 1.0f,
                        summary = "Marked Moment (QS Tile)"
                    )
                )
            }
        }
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            label = "Moment Marked"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = "Saved to Timeline"
            }
            updateTile()
        }
    }
}
