package com.omnimonitor.app.core.monitoring

import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.ChargeSessionEntity
import com.omnimonitor.app.core.database.entity.SignalDeadzoneEntity
import com.omnimonitor.app.core.timeline.TimeUtils
import com.omnimonitor.app.core.timeline.TimelineRepository

/** Writes samples to the history and raises alerts. There is one per process, so nothing is written twice. */
class TelemetryRecorder(
    private val db: AppDatabase,
    private val timeline: TimelineRepository,
    private val coordinator: MonitoringCoordinator,
    private val recipes: RecipeRunner
) {
    private var lastTransport: String? = null
    private var lastPlugged: Boolean? = null
    private var chargeSessionId: Long? = null
    private var lastRowAt: Long? = null
    private var lastDeadzoneAt: Long? = null

    suspend fun record(sample: LiveSample) {
        val battery = sample.battery
        val transport = sample.radio.activeTransport
        lastTransport?.let { if (it != transport) timeline.recordNetworkSwitch(it, transport) }
        lastTransport = transport
        coordinator.syncHotspotSessionIfChanged(sample.hotspot)
        recordCharging(sample)
        recordWeakSignal(sample)

        if (!isDue(lastRowAt, sample.takenAtElapsedMs, ROW_EVERY_MS)) return
        lastRowAt = sample.takenAtElapsedMs
        timeline.recordBatterySample(
            levelPercent = battery.levelPercent,
            temperatureC = battery.temperatureCelsius,
            voltageMv = battery.voltageMv,
            currentMicroAmps = battery.currentMicroAmps,
            statusLabel = battery.statusLabel,
            isCharging = battery.statusLabel == "Charging" || battery.statusLabel == "Full"
        )
        val measured = sample.network.hasUsagePermission
        // Right after a change of network there is no speed to store.
        if (sample.network.speedMeasured) timeline.recordNetworkSample(
            rxBytesPerSec = sample.network.rxBytesPerSec,
            txBytesPerSec = sample.network.txBytesPerSec,
            wifiBytes24h = if (measured) sample.network.wifiBytes24h else null,
            mobileBytes24h = if (measured) sample.network.mobileBytes24h else null,
            tetheringBytes24h = sample.hotspot.tetheringBytes24h,
            activeTransport = transport
        )
        sample.planUsage?.let { coordinator.checkDataPlanAlerts(it) }
        coordinator.checkBatteryHealthAlert(battery.levelPercent, battery.isPlugged)
        recipes.run(sample)
    }

    private suspend fun recordCharging(sample: LiveSample) {
        val battery = sample.battery
        // A session lasts from plugging in to unplugging, also when the phone pauses charging at a limit.
        val plugged = battery.isPlugged
        if (lastPlugged == plugged) return
        if (lastPlugged == null) {
            // The app may have been closed during the charge.
            chargeSessionId = db.sprint0Dao().openChargeSession(TimeUtils.bootId())?.id
            db.sprint0Dao().closeInterruptedChargeSessions(chargeSessionId)
        }
        lastPlugged = plugged
        if (plugged && chargeSessionId != null) return
        val now = TimeUtils.nowUtcMs()
        if (plugged) {
            chargeSessionId = db.sprint0Dao().insertChargeSession(
                ChargeSessionEntity(
                    startTimestampUtc = now,
                    startPercent = battery.levelPercent,
                    avgPowerWatts = battery.powerWatts,
                    chargerQuality = battery.chargerQuality,
                    bootId = TimeUtils.bootId()
                )
            )
        } else {
            chargeSessionId?.let { db.sprint0Dao().closeChargeSession(it, now, battery.levelPercent) }
            chargeSessionId = null
        }
    }

    private suspend fun recordWeakSignal(sample: LiveSample) {
        val radio = sample.radio
        val weak = radio.activeTransport == "Offline" || (radio.activeTransport == "Wi-Fi" && radio.wifiRssiDbm in -119..-85)
        if (!weak || !isDue(lastDeadzoneAt, sample.takenAtElapsedMs, 60_000L)) return
        lastDeadzoneAt = sample.takenAtElapsedMs
        db.sprint0Dao().insertDeadzone(
            SignalDeadzoneEntity(
                timestampUtc = TimeUtils.nowUtcMs(),
                transport = radio.activeTransport,
                rssiDbm = radio.wifiRssiDbm,
                detail = "Weak/Offline signal",
                bootId = TimeUtils.bootId()
            )
        )
    }

    private fun isDue(last: Long?, now: Long, everyMs: Long) = last == null || now - last >= everyMs

    companion object {
        const val ROW_EVERY_MS = 45_000L
    }
}
