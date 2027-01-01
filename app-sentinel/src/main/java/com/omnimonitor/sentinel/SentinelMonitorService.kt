package com.omnimonitor.sentinel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.location.GnssMeasurementsEvent
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

enum class GpsWatchState { OFF, NO_PERMISSION, PAUSED, ACTIVE }

/** Watches the camera, microphone, calls, mobile network and GPS while the app is closed. */
class SentinelMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sensorMonitor by lazy { SensorSurveillanceMonitor(applicationContext) }
    private val sink by lazy { FindingSink.create(applicationContext) }
    private val recorder by lazy { SensorEventRecorder(applicationContext, SentinelDatabase.getInstance(applicationContext), sink) }
    private val gnssWatch by lazy { GnssWatch(GainRange.of(applicationContext)) }
    private var displayManager: DisplayManager? = null
    private var telephonyCallback: Any? = null
    private var watchingGps = false
    private var lastGnssSampleMs = 0L

    private val screenOn = MutableStateFlow(true)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            screenOn.value = intent?.action == Intent.ACTION_SCREEN_ON
            if (!screenOn.value) sensorMonitor.onScreenOff()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            sensorMonitor.checkScreenCapture()
            val display = displayManager?.getDisplay(displayId) ?: return
            val mirrors = display.flags and Display.FLAG_PRESENTATION != 0 ||
                listOf("virtual", "cast", "record").any { display.name.contains(it, ignoreCase = true) }
            if (!mirrors) return
            report(
                Finding(
                    category = "VIRTUAL_DISPLAY",
                    subject = display.name,
                    title = "Screen shown somewhere else",
                    detail = "Virtual or external display added: ${display.name}",
                    severity = SurveillanceSeverity.WARNING,
                    alert = true,
                    recurs = true,
                    evidenceSource = "DisplayManager",
                    limitations = "Casting, a wireless display and screen recording all create one."
                )
            )
        }
        override fun onDisplayRemoved(displayId: Int) = sensorMonitor.checkScreenCapture()
        override fun onDisplayChanged(displayId: Int) {}
    }

    private val gnssCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val now = System.currentTimeMillis()
            if (now - lastGnssSampleMs < GnssWatch.SAMPLE_MS) return
            lastGnssSampleMs = now
            val result = gnssWatch.onEvent(event, now)
            _latestGnssResult.value = result
            if (result.severity != SurveillanceSeverity.INFO) reportGps("GNSS_INTEGRITY", "GnssMeasurementsEvent", result)
        }
    }

    private val locationListener = LocationListener { location ->
        if (GnssWatch.isLocationMock(location)) {
            val result = GnssIntegrityResult(
                isMockLocation = true,
                agcCn0Anomaly = false,
                clockJumpAnomaly = false,
                summary = "An app is feeding this phone a false location",
                severity = SurveillanceSeverity.CRITICAL
            )
            _latestGnssResult.value = result
            reportGps("GNSS_MOCK", "Location.isMock", result)
        }
    }

    private fun reportGps(category: String, source: String, result: GnssIntegrityResult) = report(
        Finding(
            category = category,
            subject = "GPS",
            title = "GPS may be wrong",
            detail = result.summary,
            severity = result.severity,
            recurs = true,
            evidenceSource = source,
            limitations = "Buildings, tunnels and test apps can also cause this."
        )
    )

    private fun report(finding: Finding) {
        scope.launch { sink.report(finding) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        SentinelAlerts.ensureChannels(this)
        goForeground(startedFromScreen = false)

        scope.launch {
            sensorMonitor.newEvents.collect { event ->
                launch {
                    runCatching { recorder.record(event, sensorMonitor.attribution.value.shizukuAvailable) }
                    runCatching { recorder.watchUpload(event) }
                }
            }
        }
        scope.launch { sensorMonitor.ended.collect { runCatching { recorder.ended(it) } } }
        sensorMonitor.start()

        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenOn.value = getSystemService(PowerManager::class.java).isInteractive
        scope.launch {
            screenOn.collectLatest { on ->
                while (on) {
                    sensorMonitor.checkScreenCapture()
                    delay(CAPTURE_CHECK_MS)
                }
            }
        }
        displayManager = getSystemService(DisplayManager::class.java)?.also { it.registerDisplayListener(displayListener, mainHandler) }
    }

    /** Also runs when the app comes to the screen, so permissions given later are picked up. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground(startedFromScreen = intent?.getBooleanExtra(EXTRA_FROM_SCREEN, false) == true)
        watchTelephony()
        watchGps()
        return START_STICKY
    }

    /** Android gives a service the location only when it was started from the screen, or with "Allow all the time". */
    private fun goForeground(startedFromScreen: Boolean) {
        val permitted = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val wanted = permitted && (startedFromScreen || SetupStep.hasBackgroundLocation(this) || _gpsState.value == GpsWatchState.ACTIVE)
        val active = wanted && runCatching {
            startForegroundAs(GpsWatchState.ACTIVE, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        }.isSuccess
        if (!active) startForegroundAs(if (permitted) GpsWatchState.PAUSED else GpsWatchState.NO_PERMISSION, base)
    }

    private fun startForegroundAs(gps: GpsWatchState, type: Int) {
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(gps), type)
        _gpsState.value = gps
    }

    @SuppressLint("MissingPermission")
    private fun watchGps() {
        if (watchingGps || _gpsState.value != GpsWatchState.ACTIVE) return
        val manager = getSystemService(LocationManager::class.java) ?: return
        watchingGps = runCatching {
            manager.registerGnssMeasurementsCallback(gnssCallback, mainHandler)
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, GnssWatch.FIX_INTERVAL_MS, 100f, locationListener, Looper.getMainLooper())
        }.isSuccess
    }

    private fun watchTelephony() {
        if (telephonyCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !granted(Manifest.permission.READ_PHONE_STATE)) return
        val manager = getSystemService(TelephonyManager::class.java) ?: return
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener, TelephonyCallback.DisplayInfoListener {
            override fun onCallStateChanged(state: Int) {
                if (state != TelephonyManager.CALL_STATE_OFFHOOK) return
                scope.launch { runCatching { recorder.reportCalls(CallTappingDetector.scan(applicationContext)) } }
            }

            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                scope.launch {
                    runCatching { RadioWatch.check(applicationContext, watching = true) { sink.report(RadioWatch.findings(it)) } }
                }
            }
        }
        runCatching {
            manager.registerTelephonyCallback(mainExecutor, callback)
            telephonyCallback = callback
        }
    }

    override fun onDestroy() {
        _isRunning.value = false
        _gpsState.value = GpsWatchState.OFF
        _latestGnssResult.value = null
        runCatching { unregisterReceiver(screenReceiver) }
        displayManager?.unregisterDisplayListener(displayListener)
        sensorMonitor.stop()
        getSystemService(LocationManager::class.java)?.let { manager ->
            runCatching { manager.unregisterGnssMeasurementsCallback(gnssCallback) }
            runCatching { manager.removeUpdates(locationListener) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let { callback ->
                runCatching { getSystemService(TelephonyManager::class.java).unregisterTelephonyCallback(callback) }
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun buildNotification(gps: GpsWatchState): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SentinelMainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SentinelAlerts.MONITOR_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_secure)
            .setContentTitle("ATIS Live Monitor Active")
            .setContentText(
                when (gps) {
                    GpsWatchState.ACTIVE -> "Watching camera, microphone, calls and GPS"
                    GpsWatchState.PAUSED -> "GPS checks paused. Open the app to resume them."
                    else -> "Watching camera, microphone and calls"
                }
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.omnimonitor.sentinel.ACTION_STOP"
        private const val EXTRA_FROM_SCREEN = "from_screen"
        private const val CAPTURE_CHECK_MS = 60_000L
        private const val NOTIF_ID = 5201
        private const val PREFS = "omnisentinel_watch"
        private const val KEY_ENABLED = "watchdog_enabled"

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
            if (enabled) onAppVisible(context) else context.stopService(Intent(context, SentinelMonitorService::class.java))
        }

        /** Call only while the app is on screen. */
        fun onAppVisible(context: Context) {
            if (!isEnabled(context)) return
            val start = Intent(context, SentinelMonitorService::class.java).putExtra(EXTRA_FROM_SCREEN, true)
            runCatching { ContextCompat.startForegroundService(context, start) }
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _gpsState = MutableStateFlow(GpsWatchState.OFF)
        val gpsState: StateFlow<GpsWatchState> = _gpsState.asStateFlow()

        private val _latestGnssResult = MutableStateFlow<GnssIntegrityResult?>(null)
        val latestGnssResult: StateFlow<GnssIntegrityResult?> = _latestGnssResult.asStateFlow()
    }
}
