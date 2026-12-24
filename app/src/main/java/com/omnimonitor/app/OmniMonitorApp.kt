package com.omnimonitor.app

import android.app.Application
import com.omnimonitor.app.core.resilience.SelfCrashGuard

class OmniMonitorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SelfCrashGuard.install(this)
    }
}
