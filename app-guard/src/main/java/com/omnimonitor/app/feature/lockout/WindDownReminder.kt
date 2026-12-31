package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter

/** Tells the child a few minutes ahead that Night Quiet or study time is about to start. */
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

    /**
     * On a child's phone always, on a shared phone only while a limited app is open: there the notification would
     * otherwise tell a parent every evening about games that nobody plays.
     */
    fun check(context: Context, trustedUtcMs: Long = TrustedTimeClock.now(context = context).trustedUtcMs) {
        val childPhone = ChildModePolicy.isChildRestricted(ParentCommandEngine.getRole(context), DeviceOwnerEnforcer.isDeviceOwner(context))
        val sharedInUse = SharedAppSessionManager.isSharedModeActive(context) && GameLockoutCoordinator.isLimitedAppOpen() &&
            !ParentModeManager.isActive(context)
        if (!childPhone && !sharedInUse) return
        for ((schedule, name) in listOf(
            GameLockoutCoordinator.sleepSchedule to "Night Quiet", GameLockoutCoordinator.studySchedule to "Study time"
        )) {
            if (!isDue(schedule, minutesBefore(context), trustedUtcMs)) continue
            OmniNotificationRouter.post(
                context = context,
                tier = NotificationTier.P2_HEADS_UP,
                dedupKey = "wind_down_${schedule.id}",
                cooldownMs = 60 * 60_000L,
                title = "$name starts at ${GameLockoutCoordinator.formatMinuteOfDay(schedule.startMinuteOfDay)}",
                body = "Games rest until ${GameLockoutCoordinator.formatMinuteOfDay(schedule.endMinuteOfDay)}. A good moment to finish up.",
                targetRoute = "lockout"
            )
        }
    }
}
