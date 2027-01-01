package com.omnimonitor.app.core.notifications

import android.Manifest
import android.annotation.SuppressLint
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
import java.util.concurrent.ConcurrentHashMap

enum class NotificationTier(
    val channelId: String,
    val channelName: String,
    val importance: Int,
    val groupKey: String
) {
    P1_ACTION_REQUIRED(
        "omni_p1_action",
        "Needs Attention",
        NotificationManager.IMPORTANCE_HIGH,
        "omni_group_p1"
    ),
    P2_HEADS_UP(
        "omni_p2_headsup",
        "Updates",
        NotificationManager.IMPORTANCE_DEFAULT,
        "omni_group_p2"
    ),
    P3_QUIET_DIGEST(
        "omni_p3_digest",
        "Quiet",
        NotificationManager.IMPORTANCE_LOW,
        "omni_group_p3"
    )
}

enum class PostResult {
    SHOWN,

    /** The same message was shown a short time ago. */
    COOLDOWN,

    /** Notifications, or this kind of them, are switched off, so nobody saw it. */
    BLOCKED
}

/**
 * Anti-fatigue 3-channel notification router (A4) with per-key cooldowns, group bundling & deep links.
 */
object OmniNotificationRouter {
    fun interface TimeRequestActionProvider {
        fun createApprovePendingIntent(
            context: Context,
            minutes: Int,
            notificationId: Int,
            requestCode: Int,
            peerId: String
        ): PendingIntent
    }

    @Volatile
    var launchIntentFactory: ((Context, String) -> Intent?)? = null

    @Volatile
    var timeRequestActionProvider: TimeRequestActionProvider? = null

    private fun buildTapIntent(context: Context, targetRoute: String): Intent {
        launchIntentFactory?.invoke(context, targetRoute)?.let { return it }
        return (context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent()).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigate_to", targetRoute)
        }
    }

    private val lastPostedByKey = ConcurrentHashMap<String, Long>()

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        NotificationTier.entries.forEach { tier ->
            // Creating it again only changes the name. The user's own settings stay.
            if (nm.getNotificationChannel(tier.channelId)?.name != tier.channelName) {
                nm.createNotificationChannel(
                    NotificationChannel(tier.channelId, tier.channelName, tier.importance)
                )
            }
        }
    }

    /** False when nothing of this kind can be seen: no permission, all switched off, or only this channel. */
    fun canShow(context: Context, tier: NotificationTier): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        ensureChannels(context)
        return context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(tier.channelId)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun shouldNotify(key: String, cooldownMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        // A clock that was set back must not keep a warning quiet until it catches up.
        val prev = lastPostedByKey[key]?.takeIf { it <= nowMs } ?: 0L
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
    ): PostResult {
        // A message that nobody can see must not start the cooldown, or it would be missing once it can be seen.
        if (!canShow(context, tier)) return PostResult.BLOCKED
        if (!shouldNotify(dedupKey, cooldownMs)) return PostResult.COOLDOWN

        val tapIntent = buildTapIntent(context, targetRoute)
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

        notify(context, notificationId, builder)
        return PostResult.SHOWN
    }

    @SuppressLint("MissingPermission") // Checked in canShow.
    private fun notify(context: Context, id: Int, builder: NotificationCompat.Builder) =
        NotificationManagerCompat.from(context).notify(id, builder.build())

    private val seenRequests = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > 256
    }

    /** Sequences restart with every pairing, so a request is known by its sender and time as well. */

    fun postTimeRequestWithActions(
        context: Context,
        sequence: Long,
        requestedMinutes: Int,
        reason: String,
        peerId: String = "",
        issuedAtUtc: Long = 0L,
        sender: String? = null
    ): Boolean {
        val dedupKey = "time_req_${peerId}_${sequence}_$issuedAtUtc"
        if (!canShow(context, NotificationTier.P1_ACTION_REQUIRED)) return false
        synchronized(seenRequests) {
            if (seenRequests.put(dedupKey, Unit) != null) return false
        }
        if (!shouldNotify(dedupKey, 5_000L)) return false
        val notifId = dedupKey.hashCode()

        val tapIntent = buildTapIntent(context, "lockout")
        val tapPi = PendingIntent.getActivity(
            context,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val tier = NotificationTier.P1_ACTION_REQUIRED
        val builder = NotificationCompat.Builder(context, tier.channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle((sender ?: "Extra Time Request") + ": +${requestedMinutes}m")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$reason — tap Approve to send over Wi-Fi."))
            .setGroup(tier.groupKey)
            .setAutoCancel(true)
            .setContentIntent(tapPi)

        val actionProvider = timeRequestActionProvider
        if (actionProvider != null) {
            // Ids of neighbouring requests differ by one, so notifId + 1 would replace another request's button.
            val approvePi = actionProvider.createApprovePendingIntent(
                context, requestedMinutes, notifId, "$dedupKey/approve".hashCode(), peerId
            )
            builder.addAction(0, "Approve +${requestedMinutes}m", approvePi)
            if (requestedMinutes > 5) {
                val counterPi = actionProvider.createApprovePendingIntent(context, 5, notifId, "$dedupKey/five".hashCode(), peerId)
                builder.addAction(0, "Give +5m", counterPi)
            }
        }
        notify(context, notifId, builder)
        return true
    }
}
