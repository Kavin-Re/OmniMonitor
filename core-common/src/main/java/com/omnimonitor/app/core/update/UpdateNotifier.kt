package com.omnimonitor.app.core.update

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.omnimonitor.core.R

/** The notifications of the updater. They share one ID, so only the latest state is shown. Each returns whether it is seen. */
class UpdateNotifier internal constructor(private val config: UpdateConfig) {
    private val name = config.appName

    internal fun postReadyToInstall(context: Context, confirm: Intent): Boolean =
        post(context, "$name update ready", "Tap to install the verified update.", confirm)

    internal fun postPermissionNeeded(context: Context, tag: String): Boolean =
        post(context, "$name $tag is available", "${config.whereToFind} and allow $name to install it.")

    internal fun postWaitsForWifi(context: Context, tag: String, size: String): Boolean = post(
        context, "$name $tag is available",
        "It downloads on Wi-Fi. To use mobile data${if (size.isEmpty()) "" else " ($size)"}, ${config.whereToFind.replaceFirstChar { it.lowercase() }}."
    )

    internal fun postRefusedByVerification(context: Context, tag: String, text: String): Boolean =
        post(context, "Android refused $name $tag", text)

    fun cancel(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(config.notificationId)

    private fun post(context: Context, title: String, text: String, open: Intent = config.openApp(context)): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!config.channel.canShow(context)) return false
        // CANCEL_CURRENT, because a waiting PendingIntent can still point to an install session that is gone.
        val tap = PendingIntent.getActivity(
            context, config.notificationId, open, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, config.channel.id)
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        return runCatching { manager.notify(config.notificationId, notification) }.isSuccess
    }
}
