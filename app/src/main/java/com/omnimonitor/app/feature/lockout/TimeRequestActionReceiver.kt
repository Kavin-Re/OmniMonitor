package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles 1-tap "Approve +Xm" / "Give +5m" notification actions on the Primary Phone
 * and immediately flushes the signed pass over home Wi-Fi P2P / BLE / Relay without
 * calling background startForegroundService.
 */
class TimeRequestActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_APPROVE_TIME) return
        val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (notifId != 0) nm?.cancel(notifId)

        val appCtx = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (minutes > 0 && ParentCommandEngine.getRole(appCtx) == DeviceRole.ADULT_PARENT) {
                    val b32 = ParentCommandEngine.getPairedSecretBase32(appCtx) ?: return@launch
                    val secretBytes = TotpEngine.decodeBase32(b32)
                    if (secretBytes.isEmpty()) return@launch
                    val tok = ParentCommandEngine.signCommand(
                        secretBytes = secretBytes,
                        type = ParentCommandType.GRANT_PASS,
                        ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
                        valueMinutes = minutes.coerceIn(1, 240),
                        sequence = ParentCommandEngine.nextParentSequence(appCtx),
                        issuedAtUtc = TrustedTimeClock.now().trustedUtcMs
                    ).toTokenString()
                    P2pSyncQueue.enqueue(appCtx, tok)
                    ParentCommandEngine.clearPendingChildRequest(appCtx)
                    runCatching { RemoteRelayClient.pushToken(appCtx, tok) }
                    runCatching { WifiP2pSyncManager(appCtx).startSyncSession(onState = { _, _ -> }, onStatusUpdated = {}) }
                    runCatching { BleP2pSyncManager(appCtx).startSyncSession(lowLatency = true) }
                } else {
                    ParentCommandEngine.clearPendingChildRequest(appCtx)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_APPROVE_TIME = "com.omnimonitor.app.ACTION_APPROVE_TIME_REQUEST"
        const val EXTRA_MINUTES = "extra_minutes"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}
