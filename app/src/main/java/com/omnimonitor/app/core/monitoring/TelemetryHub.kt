package com.omnimonitor.app.core.monitoring

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.resilience.SelfCrashGuard
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.battery.BatteryTelemetry
import com.omnimonitor.app.telemetry.cpuram.CpuRamSnapshot
import com.omnimonitor.app.telemetry.cpuram.CpuRamTelemetry
import com.omnimonitor.app.telemetry.network.NetworkSnapshot
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import com.omnimonitor.app.telemetry.radio.RadioTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class LiveSample(
    val takenAtElapsedMs: Long,
    val network: NetworkSnapshot,
    val battery: BatterySnapshot,
    val cpuRam: CpuRamSnapshot = CpuRamSnapshot(),
    val radio: RadioSnapshot = RadioSnapshot(),
    val hotspot: HotspotSnapshot = HotspotSnapshot(),
    val planUsage: PlanUsage? = null
)

/**
 * The only place that measures the phone. Screens, the live service, the HUD, the widget, the worker and
 * automations all read from here. It samples only while someone listens to [live], and a few seconds longer.
 */
class TelemetryHub(
    private val scope: CoroutineScope,
    private val elapsedMs: () -> Long,
    private val measure: () -> LiveSample,
    private val record: suspend (LiveSample) -> Unit,
    private val primeSpeed: () -> Unit = {},
    private val screenOn: StateFlow<Boolean> = MutableStateFlow(true)
) {
    /** Somebody reads the values in a browser, so the dark screen of this phone does not matter. */
    val watchedRemotely = MutableStateFlow(false)

    private val oneAtATime = Mutex()

    @Volatile
    private var latest: LiveSample? = null

    private val sampling: Flow<LiveSample> = flow {
        while (true) {
            // One bad reading must not end the sampling, or the app.
            val sample = try {
                take()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sample skipped", e)
                null
            }
            if (sample != null) emit(sample)
            pause()
        }
    }

    /** With a dark screen nobody sees the numbers, and the history needs no more than one a minute. */
    private suspend fun pause() {
        if (screenOn.value || watchedRemotely.value) return delay(PERIOD_MS)
        withTimeoutOrNull(DARK_PERIOD_MS) { combine(screenOn, watchedRemotely) { on, remote -> on || remote }.first { it } }
    }

    val live: SharedFlow<LiveSample> =
        sampling.shareIn(scope, SharingStarted.WhileSubscribed(KEEP_ALIVE_MS), replay = 1)

    /** The latest sample, or a new one when it is older than [maxAgeMs]. For work that runs once. */
    suspend fun current(maxAgeMs: Long = 5_000L): LiveSample {
        latest?.let { if (elapsedMs() - it.takenAtElapsedMs <= maxAgeMs) return it }
        // Speed is a difference between two readings, so measure over a second rather than since who knows when.
        primeSpeed()
        delay(1_000L)
        return take()
    }

    /** Stops for good. Used before the database is replaced and the process restarts. */
    fun shutDown() = scope.cancel()

    private suspend fun take(): LiveSample = oneAtATime.withLock {
        val sample = measure()
        latest = sample
        record(sample)
        sample
    }

    companion object {
        const val PERIOD_MS = 1_500L
        const val DARK_PERIOD_MS = 60_000L
        const val KEEP_ALIVE_MS = 5_000L
        private const val TAG = "TelemetryHub"

        @Volatile
        private var instance: TelemetryHub? = null

        fun get(context: Context): TelemetryHub = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context): TelemetryHub {
            val db = AppDatabase.getInstance(context)
            val prefs = DataPlanPreferences(context)
            val coordinator = MonitoringCoordinator(context, prefs, db)
            val recorder = TelemetryRecorder(
                db, TimelineRepository(context, db, prefs), coordinator, RecipeRunner(context, db, prefs)
            )
            val network = NetworkTelemetry(context)
            val battery = Throttled(15_000L, BatteryTelemetry(context)::sample)
            val cpuRam = CpuRamTelemetry(context)
            val radio = RadioTelemetry(context)
            val tethering = Throttled(45_000L, coordinator::queryTetheringBytes24h)
            val plan = Throttled(60_000L) { coordinator.queryPlanUsage() }
            return TelemetryHub(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                elapsedMs = SystemClock::elapsedRealtime,
                measure = {
                    LiveSample(
                        takenAtElapsedMs = SystemClock.elapsedRealtime(),
                        network = network.sample(),
                        battery = battery.get(),
                        cpuRam = cpuRam.sample(),
                        radio = radio.sample(),
                        hotspot = coordinator.hotspotSnapshot(tethering.get()),
                        planUsage = plan.get()
                    )
                },
                record = { if (!SelfCrashGuard.safeModeActive) recorder.record(it) },
                primeSpeed = { network.sampleSpeedOnly() },
                screenOn = ScreenState.isOn(context)
            )
        }
    }
}

/** Keeps a slow reading for a while instead of repeating it with every sample. */
internal class Throttled<T>(
    private val keepMs: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val read: () -> T
) {
    constructor(keepMs: Long, read: () -> T) : this(keepMs, SystemClock::elapsedRealtime, read)

    private var readAt: Long? = null
    private var value: T? = null

    @Synchronized
    @Suppress("UNCHECKED_CAST")
    fun get(): T {
        val at = readAt
        if (at == null || now() - at >= keepMs) {
            value = read()
            readAt = now()
        }
        return value as T
    }
}
