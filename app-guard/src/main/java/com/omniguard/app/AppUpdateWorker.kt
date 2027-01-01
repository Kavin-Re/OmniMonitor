package com.omniguard.app

import android.content.Context
import androidx.work.WorkerParameters
import com.omnimonitor.app.core.update.UpdateWorker
import com.omnimonitor.app.feature.lockout.AppUpdateManager

/** The daily check for a new OmniGuard. */
class AppUpdateWorker(appContext: Context, params: WorkerParameters) : UpdateWorker(appContext, params) {
    override val updater get() = AppUpdateManager
    override val schedule get() = Companion

    companion object : Schedule({ AppUpdateManager }, AppUpdateWorker::class.java, "omniguard_daily_auto_update")
}
