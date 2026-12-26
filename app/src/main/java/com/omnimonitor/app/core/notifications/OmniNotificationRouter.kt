package com.omnimonitor.app.core.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.omnimonitor.app.MainActivity
import java.util.concurrent.ConcurrentHashMap

enum class NotificationTier(
    val channelId: String,
    val channelName: String,
    val importance: Int,
    val groupKey: String
) {
    P1_ACTION_REQUIRED(
        "omni_p1_action",
        "P1 Action Required",
        NotificationManager.IMPORTANCE_HIGH,
        "omni_group_p1"
    ),
    P2_HEADS_UP(
        "omni_p2_headsup",
        "P2 Heads-Up",
        NotificationManager.IMPORTANCE_DEFAULT,
        "omni_group_p2"
    ),
    P3_QUIET_DIGEST(
        "omni_p3_digest",
        "P3 Quiet Digest",
        NotificationManager.IMPORTANCE_LOW,
        "omni_group_p3"
    )
}

/**
 * Anti-fatigue 3-channel notification router (A4) with per-key cooldowns, group bundling & deep links.
 */
object OmniNotificationRouter {
    private val lastPostedByKey = ConcurrentHashMap<String, Long>()

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        NotificationTier.entries.forEach { tier ->
            if (nm.getNotificationChannel(tier.channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(tier.channelId, tier.channelName, tier.importance)
                )
            }
        }
    }

    fun shouldNotify(key: String, cooldownMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prev = lastPostedByKey[key] ?: 0L
        if (nowMs - prev < cooldownMs) return false
        if (lastPostedByKey.size >= 512) {
            val cutoff = nowMs - maxOf(cooldownMs, 3_600_000L)
            lastPostedByKey.entries.removeIf { it.value < cutoff }
            if (lastPostedByKey.size >= 512) {
                lastPostedByKey.clear()
            }
        }
        lastPostedByKey[key] = nowMs
        return true
    }

    fun post(
        context: Context,
        tier: NotificationTier,
        dedupKey: String,
        title: String,
        body: String,
        targetRoute: String,
        actionLabel: String? = null,
        cooldownMs: Long = 30 * 60_000L,
        notificationId: Int = dedupKey.hashCode()
    ): Boolean {
        if (!shouldNotify(dedupKey, cooldownMs)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        }
        ensureChannels(context)

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigate_to", targetRoute)
        }
        val pi = PendingIntent.getActivity(
            context,
            notificationId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, tier.channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setGroup(tier.groupKey)
            .setAutoCancel(true)
            .setContentIntent(pi)

        if (actionLabel != null) {
            builder.addAction(0, actionLabel, pi)
        }

        NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        return true
    }

    private val seenRequestSeqs = mutableSetOf<Long>()

    fun postTimeRequestWithActions(
        context: Context,
        sequence: Long,
        requestedMinutes: Int,
        reason: String
    ): Boolean {
        synchronized(seenRequestSeqs) {
            if (!seenRequestSeqs.add(sequence)) return false
            if (seenRequestSeqs.size > 256) seenRequestSeqs.clear()
        }
        val dedupKey = "time_req_$sequence"
        if (!shouldNotify(dedupKey, 5_000L)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        }
        ensureChannels(context)
        val notifId = dedupKey.hashCode()

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigate_to", "lockout")
        }
        val tapPi = PendingIntent.getActivity(
            context,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val approveIntent = Intent(context, com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver::class.java).apply {
            action = com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver.ACTION_APPROVE_TIME
            putExtra(com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver.EXTRA_MINUTES, requestedMinutes)
            putExtra(com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val approvePi = PendingIntent.getBroadcast(
            context,
            notifId + 1,
            approveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val counterIntent = Intent(context, com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver::class.java).apply {
            action = com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver.ACTION_APPROVE_TIME
            putExtra(com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver.EXTRA_MINUTES, 5)
            putExtra(com.omnimonitor.app.feature.lockout.TimeRequestActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val counterPi = PendingIntent.getBroadcast(
            context,
            notifId + 2,
            counterIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val tier = NotificationTier.P1_ACTION_REQUIRED
        val builder = NotificationCompat.Builder(context, tier.channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Extra Time Request: +${requestedMinutes}m")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$reason — tap Approve to send over Wi-Fi."))
            .setGroup(tier.groupKey)
            .setAutoCancel(true)
            .setContentIntent(tapPi)
            .addAction(0, "Approve +${requestedMinutes}m", approvePi)
        if (requestedMinutes > 5) {
            builder.addAction(0, "Give +5m", counterPi)
        }
        NotificationManagerCompat.from(context).notify(notifId, builder.build())
        return true
    }
}
