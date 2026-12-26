package com.omnimonitor.app.telemetry.forensics

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Isolated-process sandbox service for untrusted APK/ELF/JPEG binary inspection.
 */
class IsolatedForensicsService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
