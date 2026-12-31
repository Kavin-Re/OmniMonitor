package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter

/** Tells the child a few minutes ahead that Night Quiet is about to start. */
object WindDownReminder {
    val CHOICES = listOf(10, 5, 2)
    private const val PREFS = "omni_child_space"

    fun minutesBefore(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("wind_down_min", 5)

    fun setMinutesBefore(context: Context, minutes: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("wind_down_min", minutes).apply()
    }

    fun isDue(schedule: LockScheduleWindow, minutesBefore: Int, trustedUtcMs: Long): Boolean {
        val start = (schedule.startMinuteOfDay - minutesBefore + 1440) % 1440
        val leadIn = schedule.copy(startMinuteOfDay = start, endMinuteOfDay = schedule.startMinuteOfDay)
        return ScheduleAndBurstEngine.isWithinSchedule(leadIn, trustedUtcMs)
    }

    fun check(context: Context, trustedUtcMs: Long = TrustedTimeClock.now(context = context).trustedUtcMs) {
        val schedule = GameLockoutCoordinator.sleepSchedule
        if (!isDue(schedule, minutesBefore(context), trustedUtcMs)) return
        if (!ChildModePolicy.isChildRestricted(ParentCommandEngine.getRole(context), DeviceOwnerEnforcer.isDeviceOwner(context))) return
        OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P1_ACTION_REQUIRED,
            dedupKey = "wind_down",
            cooldownMs = 60 * 60_000L,
            title = "Time to wind down",
            body = "Night Quiet starts at ${GameLockoutCoordinator.formatMinuteOfDay(schedule.startMinuteOfDay)}.",
            targetRoute = "lockout"
        )
    }
}
