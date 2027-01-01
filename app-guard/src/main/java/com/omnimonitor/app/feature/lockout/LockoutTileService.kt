package com.omnimonitor.app.feature.lockout

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.omniguard.app.GuardMainActivity
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class LockoutTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        CoroutineScope(Dispatchers.IO).launch {
            // A failed read says nothing about the limits, so the tile keeps what it showed.
            val status = runCatching { GuardStatusResolver.load(applicationContext).first }.getOrNull() ?: return@launch
            val enabled = status != GuardStatus.Paused
            qsTile?.apply {
                state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                label = "Game Lock"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    subtitle = when (status) {
                        GuardStatus.Paused -> "Paused"
                        is GuardStatus.ParentMode -> "Parent Mode on"
                        is GuardStatus.LockedByParent -> "Locked by parent"
                        is GuardStatus.StudySprint -> "Study sprint"
                        is GuardStatus.Pass -> "Pass active"
                        is GuardStatus.NightQuiet -> "Night Quiet"
                        is GuardStatus.Study -> "Study time"
                        is GuardStatus.Break -> "On break"
                        is GuardStatus.SaveGrace -> "Saving..."
                        is GuardStatus.Exhausted -> if (status.nonePlanned) "No play today" else "Time up"
                        is GuardStatus.Available -> "${(status.leftMs / 60_000L).coerceAtLeast(1)}m left"
                    }
                }
                updateTile()
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val intent = if (ParentModeManager.isOffered(this)) {
            LockedAppActivity.parentEntryIntent(this)
        } else {
            Intent(this, GuardMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", "lockout")
            }
        }
        unlockAndRun {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    4101,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }
}
