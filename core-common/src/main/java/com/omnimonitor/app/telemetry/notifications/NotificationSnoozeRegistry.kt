package com.omnimonitor.app.telemetry.notifications

object NotificationSnoozeRegistry {
    @Volatile
    var snoozedPackages: Set<String> = emptySet()

    @Volatile
    var snoozeDurationMs: Long = 3_600_000L
}
