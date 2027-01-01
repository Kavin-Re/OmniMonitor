package com.omnimonitor.app.core.monitoring

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class LiveMonitorTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).apply {
            launch { LiveMonitorService.isRunning.collect(::show) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    private fun show(running: Boolean) {
        qsTile?.apply {
            state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Live Monitor"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (LiveMonitorService.isRunning.value) LiveMonitorControl.stop(this) else LiveMonitorControl.start(this)
    }
}
