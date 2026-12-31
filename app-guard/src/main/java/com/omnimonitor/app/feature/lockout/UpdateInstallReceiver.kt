package com.omnimonitor.app.feature.lockout

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Handles PackageInstaller callbacks for OmniGuard self-updates.
 *
 * - STATUS_PENDING_USER_ACTION: opens the 1-tap system install dialog when user-initiated,
 *   or posts a notification when downloaded in the background.
 * - STATUS_SUCCESS: cleans staged files (GuardBootReceiver also runs MY_PACKAGE_REPLACED).
 * - STATUS_FAILURE*: cleans staged files and logs OTA_FAILED.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        val userInitiated = intent.getBooleanExtra(EXTRA_USER_INITIATED, false)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                } ?: return
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (userInitiated) {
                    runCatching { context.startActivity(confirmIntent) }
                        .onFailure { postInstallPromptNotification(context, confirmIntent) }
                } else {
                    postInstallPromptNotification(context, confirmIntent)
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                File(context.filesDir, "ota").deleteRecursively()
            }

            else -> {
                File(context.filesDir, "ota").deleteRecursively()
                val pending = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        AppDatabase.getInstance(context).lockDao().insertLockEvent(
                            LockEventEntity(
                                timestampUtc = System.currentTimeMillis(),
                                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                                bootId = "ota",
                                ruleId = null,
                                packageName = context.packageName,
                                userSerial = 0,
                                eventType = "OTA_FAILED",
                                detail = "Install failed ($status): $message".take(180),
                                metadataJson = null
                            )
                        )
                    } catch (_: Throwable) {
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun postInstallPromptNotification(context: Context, confirmIntent: Intent) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "App updates",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            confirmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("OmniGuard update ready")
            .setContentText("Tap to install the verified update.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.omniguard.app.action.UPDATE_INSTALL_STATUS"
        const val EXTRA_USER_INITIATED = "extra_user_initiated"
        private const val CHANNEL_ID = "omniguard_updates"
        private const val NOTIFICATION_ID = 4208
    }
}
