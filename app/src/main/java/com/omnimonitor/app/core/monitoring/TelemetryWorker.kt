package com.omnimonitor.app.core.monitoring

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.telemetry.battery.BatteryTelemetry
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.radio.RadioTelemetry
import java.util.concurrent.TimeUnit

class TelemetryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            if (com.omnimonitor.app.core.resilience.SelfCrashGuard.safeModeActive) {
                return Result.success()
            }
            val ctx = applicationContext
            val db = AppDatabase.getInstance(ctx)
            val prefs = DataPlanPreferences(ctx)
            val repo = TimelineRepository(ctx, db, prefs)
            val coordinator = MonitoringCoordinator(ctx, db, prefs, repo)

            runCatching { repo.ingestUsageEventsSinceCheckpoint() }

            val battery = BatteryTelemetry(ctx).sample()
            repo.recordBatterySample(
                levelPercent = battery.levelPercent,
                temperatureC = battery.temperatureCelsius,
                voltageMv = battery.voltageMv,
                currentMicroAmps = battery.currentMicroAmps,
                statusLabel = battery.statusLabel,
                isCharging = battery.statusLabel == "Charging" || battery.statusLabel == "Full"
            )

            val net = NetworkTelemetry(ctx).sample()
            val radio = RadioTelemetry(ctx).sample()
            val hotspot = coordinator.sampleHotspotStateAndAccounting()
            coordinator.syncHotspotSessionIfChanged(hotspot)

            repo.recordNetworkSample(
                rxBytesPerSec = net.rxBytesPerSec,
                txBytesPerSec = net.txBytesPerSec,
                wifiBytes24h = net.wifiBytes24h,
                mobileBytes24h = net.mobileBytes24h,
                tetheringBytes24h = hotspot.tetheringBytes24h,
                activeTransport = radio.activeTransport
            )
            coordinator.checkDataPlanAlerts(net.mobileBytes24h)
            runCatching {
                if (com.omnimonitor.app.feature.lockout.RemoteRelayClient.isEnabled(ctx)) {
                    val tokens = com.omnimonitor.app.feature.lockout.RemoteRelayClient.pollTokens(ctx)
                    val lockDao = db.lockDao()
                    val nowUtc = com.omnimonitor.app.feature.lockout.TrustedTimeClock.now().trustedUtcMs
                    tokens.forEach { tok ->
                        com.omnimonitor.app.feature.lockout.QrPairingAndCommandHandler.handleScannedPayload(
                            ctx, lockDao, tok, nowUtc
                        )
                    }
                }
                com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.reconcileChangedPackages(ctx)
                com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.tickEnforcement(ctx)
                db.openHelper.writableDatabase.execSQL("DELETE FROM mesh_outbox WHERE sent = 1")
                db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                val shouldKeepAlive = com.omnimonitor.app.feature.lockout.ChildModePolicy.isChildRestricted(
                    com.omnimonitor.app.feature.lockout.ParentCommandEngine.getRole(ctx),
                    com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer.isDeviceOwner(ctx)
                ) || com.omnimonitor.app.feature.lockout.SharedAppSessionManager.isSharedModeActive(ctx)
                if (shouldKeepAlive && !LiveMonitorService.isRunning.value) {
                    MonitorRuntime(ctx).startForegroundMonitorSafely()
                }
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "omnimonitor_periodic_telemetry"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<TelemetryWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
