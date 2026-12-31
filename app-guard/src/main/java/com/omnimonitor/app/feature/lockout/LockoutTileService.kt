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
            val enabled = runCatching {
                AppDatabase.getInstance(applicationContext).lockDao().getEnabledRules().isNotEmpty()
            }.getOrDefault(false)
            val parentMode = ParentModeManager.isActive(applicationContext)
            val lockedCount = GameLockoutCoordinator.currentlyLockedPackages.size
            qsTile?.apply {
                state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                label = "Game Lock"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    subtitle = when {
                        parentMode -> "Parent Mode on"
                        lockedCount > 0 -> "$lockedCount locked"
                        enabled -> "Active"
                        else -> "Paused"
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
