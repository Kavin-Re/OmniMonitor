package com.omnimonitor.app.feature.lockout

/** The clock on the screen, which is also the one of Android's usage events. Tests move it together with the uptime. */
internal object WallClock {
    @Volatile
    internal var source: () -> Long = System::currentTimeMillis

    fun nowMs(): Long = source()
}
