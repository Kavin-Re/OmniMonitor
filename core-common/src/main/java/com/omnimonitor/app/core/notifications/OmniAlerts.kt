package com.omnimonitor.app.core.notifications

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.omnimonitor.core.R
import java.time.Instant
import java.time.ZoneId

enum class NotificationTier(val channel: AlertChannel) {
    P1_ACTION_REQUIRED(AlertChannel("omni_p1_action", "Needs Attention", NotificationManager.IMPORTANCE_HIGH, group = "omni_group_p1")),
    P2_HEADS_UP(AlertChannel("omni_p2_headsup", "Updates", NotificationManager.IMPORTANCE_DEFAULT, group = "omni_group_p2")),
    P3_QUIET_DIGEST(AlertChannel("omni_p3_digest", "Quiet", NotificationManager.IMPORTANCE_LOW, group = "omni_group_p3"));

    val channelId get() = channel.id
}

enum class PostResult {
    SHOWN,

    /** The same message was shown a short time ago. */
    COOLDOWN,

    /** Notifications, or this kind of them, are switched off, so nobody saw it. */
    BLOCKED
}

/** One message. [key] names what it is about: the same key is held back for [cooldownMs], also after a restart. */
data class AlertSpec(
    val channel: AlertChannel,
    val key: String,
    val title: String,
    val body: String,
    /** The page to open, as the app's own launch intent understands it. */
    val route: String,
    val actionLabel: String? = null,
    val cooldownMs: Long = 30 * 60_000L,
    /** 0 for no limit. */
    val maxPerHour: Int = 0,
    val notificationId: Int = key.hashCode(),
    val tag: String? = null
)

/** The way to show a message in every app. Service and timer notifications are built where they are needed. */
object OmniAlerts {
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

    private const val TIMES = "omni_alert_times"
    private const val HOUR_MS = 60 * 60_000L
    private const val MAX_KEYS = 512
    private val QUIET_HOURS = setOf(22, 23, 0, 1, 2, 3, 4, 5, 6)

    private fun times(context: Context) = context.getSharedPreferences(TIMES, Context.MODE_PRIVATE)

    fun ensureChannels(context: Context) = NotificationTier.entries.forEach { it.channel.ensure(context) }

    fun canShow(context: Context, tier: NotificationTier): Boolean = tier.channel.canShow(context)

    /**
     * Whether [key] may be shown now, and if so, counts it. The times are stored, because a worker often gets a fresh
     * process. A time in the future, after the clock was set back, does not count.
     */
    @Synchronized
    fun shouldNotify(
        context: Context, key: String, cooldownMs: Long, nowMs: Long = System.currentTimeMillis(), maxPerHour: Int = 0
    ): Boolean {
        val store = times(context)
        val before = parse(store.getString(key, null)).filter { it <= nowMs }
        if (before.any { nowMs - it < cooldownMs }) return false
        if (maxPerHour > 0 && before.count { nowMs - it < HOUR_MS } >= maxPerHour) return false
        store.edit().apply {
            if (store.all.size >= MAX_KEYS) {
                val byAge = store.all.keys.sortedBy { parse(store.getString(it, null)).maxOrNull() ?: 0L }
                byAge.take(MAX_KEYS / 2).forEach { remove(it) }
            }
            putString(key, (before.takeLast(maxOf(maxPerHour, 1) - 1) + nowMs).joinToString(","))
        }.apply()
        return true
    }

    private fun parse(times: String?) = times.orEmpty().split(',').mapNotNull { it.toLongOrNull() }

    /** What [key] is about is over, so the next time is news again. */
    @Synchronized
    fun forget(context: Context, key: String) {
        if (times(context).contains(key)) times(context).edit().remove(key).apply()
    }

    internal fun isQuietHour(nowMs: Long, zone: ZoneId): Boolean = Instant.ofEpochMilli(nowMs).atZone(zone).hour in QUIET_HOURS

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
    ): PostResult = post(context, AlertSpec(tier.channel, dedupKey, title, body, targetRoute, actionLabel, cooldownMs, notificationId = notificationId))

    fun post(context: Context, spec: AlertSpec, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): PostResult {
        val channel = spec.channel.quiet?.takeIf { spec.channel.quietHoursOn(context) && isQuietHour(nowMs, zone) } ?: spec.channel
        // A message that nobody can see must not start the cooldown, or it would be missing once it can be seen.
        if (!channel.canShow(context)) return PostResult.BLOCKED
        if (!shouldNotify(context, spec.key, spec.cooldownMs, nowMs, spec.maxPerHour)) return PostResult.COOLDOWN

        val pi = PendingIntent.getActivity(
            context,
            spec.notificationId + spec.tag.hashCode(),
            buildTapIntent(context, spec.route),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle(spec.title)
            .setContentText(spec.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(spec.body))
            .setGroup(channel.group)
            .setAutoCancel(true)
            .setContentIntent(pi)
        if (spec.actionLabel != null) builder.addAction(0, spec.actionLabel, pi)
        notify(context, spec.notificationId, builder, spec.tag)
        return PostResult.SHOWN
    }

    @SuppressLint("MissingPermission") // Checked in canShow.
    private fun notify(context: Context, id: Int, builder: NotificationCompat.Builder, tag: String? = null) =
        NotificationManagerCompat.from(context).notify(tag, id, builder.build())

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
        // The other phone repeats a request until it is answered.
        if (!shouldNotify(context, dedupKey, 7 * 24 * HOUR_MS)) return false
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
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle((sender ?: "Extra Time Request") + ": +${requestedMinutes}m")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$reason — tap Approve to send over Wi-Fi."))
            .setGroup(tier.channel.group)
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
