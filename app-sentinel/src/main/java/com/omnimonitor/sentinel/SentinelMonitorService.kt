package com.omnimonitor.sentinel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Continuous foreground ATIS collector:
 * - Keeps CameraManager.AvailabilityCallback & AudioRecordingCallback active when app is backgrounded.
 * - Correlates events with live UsageEvents foreground app, CallTappingDetector, and AppBaselineEntity.
 * - Registers live GnssMeasurementsEvent & Location.isMock() checks when ACCESS_FINE_LOCATION is granted.
 */
class SentinelMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var sensorMonitor: SensorSurveillanceMonitor
    private var collectorJob: Job? = null
    private var maintenanceJob: Job? = null
    private var locationManager: LocationManager? = null
    private var displayManager: DisplayManager? = null
    private var telephonyCallback: Any? = null
    private var lastClockDiscontinuity: Int? = null
    private var lastGnssSampleMs: Long = 0L
    private val lastAlertByType = ConcurrentHashMap<String, Long>()

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                scope.launch {
                    val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    val micLive = runCatching { am?.activeRecordingConfigurations?.isNotEmpty() == true }.getOrDefault(false)
                    if (micLive) {
                        postSecurityAlert(
                            "SCREEN_OFF_SENSOR",
                            "Microphone active while screen off",
                            "AudioManager reports active recording immediately after screen-off."
                        )
                    }
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            val disp = displayManager?.getDisplay(displayId) ?: return
            if (disp.flags and android.view.Display.FLAG_PRESENTATION != 0 ||
                disp.name.contains("virtual", ignoreCase = true) ||
                disp.name.contains("cast", ignoreCase = true) ||
                disp.name.contains("record", ignoreCase = true)
            ) {
                scope.launch {
                    SentinelDatabase.getInstance(applicationContext).atisEventDao().insert(
                        AtisEventEntity(
                            timestampMs = System.currentTimeMillis(),
                            eventType = "VIRTUAL_DISPLAY",
                            packageName = null,
                            classification = AtisClassification.UNUSUAL.label,
                            evidenceSource = "DisplayManager",
                            detail = "Virtual or external display added: ${disp.name} (id=$displayId)",
                            limitations = "Screen casting, wireless display, or screen recording creates a virtual display."
                        )
                    )
                }
            }
        }
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {}
    }

    private val gnssCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(eventArgs: GnssMeasurementsEvent) {
            val now = System.currentTimeMillis()
            if (now - lastGnssSampleMs < 60_000L) return
            lastGnssSampleMs = now
            val (res, newDisc) = GnssSpoofDetector.analyzeEvent(eventArgs, lastClockDiscontinuity)
            lastClockDiscontinuity = newDisc
            _latestGnssResult.value = res
            if (res.severity != SurveillanceSeverity.INFO) {
                scope.launch {
                    SentinelDatabase.getInstance(applicationContext).atisEventDao().insert(
                        AtisEventEntity(
                            timestampMs = now,
                            eventType = "GNSS_INTEGRITY",
                            packageName = null,
                            classification = if (res.severity == SurveillanceSeverity.CRITICAL) {
                                AtisClassification.UNEXPLAINED.label
                            } else {
                                AtisClassification.UNUSUAL.label
                            },
                            evidenceSource = "GnssMeasurementsEvent",
                            detail = res.summary,
                            limitations = "Heuristic on C/N0 spread, AGC, and GnssClock; multipath or indoor attenuation may affect readings."
                        )
                    )
                }
            }
        }
    }

    private val locationListener = LocationListener { loc: Location ->
        if (GnssSpoofDetector.isLocationMock(loc)) {
            val res = GnssIntegrityResult(
                isMockLocation = true,
                agcCn0Anomaly = false,
                clockJumpAnomaly = false,
                summary = "Mock location provider reported on fix",
                severity = SurveillanceSeverity.CRITICAL
            )
            _latestGnssResult.value = res
            scope.launch {
                SentinelDatabase.getInstance(applicationContext).atisEventDao().insert(
                    AtisEventEntity(
                        timestampMs = System.currentTimeMillis(),
                        eventType = "GNSS_MOCK",
                        packageName = null,
                        classification = AtisClassification.UNEXPLAINED.label,
                        evidenceSource = "Location.isMock",
                        detail = res.summary,
                        limitations = "Indicates mock location flag is set on the received Location fix."
                    )
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        ensureChannel()
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else 0
        )

        sensorMonitor = SensorSurveillanceMonitor(applicationContext)
        sensorMonitor.start()

        val db = SentinelDatabase.getInstance(applicationContext)
        val eventDao = db.atisEventDao()
        val baselineDao = db.baselineDao()

        collectorJob = scope.launch {
            sensorMonitor.newEvents.collect { latest ->
                val callFindings = CallTappingDetector.scan(applicationContext)
                val callActive = callFindings.any { it.severity == SurveillanceSeverity.CRITICAL }
                val fgPkg = latest.foregroundPackage ?: AtisContextCorrelator.resolveForegroundPackage(applicationContext, latest.timestampMs)
                val baseline = latest.attributedPackage?.let { baselineDao.getBaseline(it) }
                val deviation = AtisBaselineEngine.isSensorDeviation(baseline, latest.sensorType)
                val classified = AtisContextCorrelator.classifySensorEvent(
                    event = latest,
                    isCallActive = callActive,
                    foregroundPackage = fgPkg,
                    shizukuAvailable = sensorMonitor.attribution.value.shizukuAvailable,
                    baselineDeviation = deviation
                )
                eventDao.insert(
                    AtisEventEntity(
                        timestampMs = classified.timestampMs,
                        eventType = classified.eventType,
                        packageName = classified.packageName,
                        classification = classified.classification.label,
                        evidenceSource = classified.evidenceSource,
                        detail = classified.detail,
                        limitations = classified.limitations
                    )
                )
                if (classified.classification == AtisClassification.UNEXPLAINED) {
                    postSecurityAlert(
                        eventType = classified.eventType,
                        title = classified.plainHeadline,
                        body = classified.detail
                    )
                }
            }
        }

        registerTelephonyWatchdog(eventDao)
        maintenanceJob = scope.launch {
            while (isActive) {
                val thirtyDaysAgo = System.currentTimeMillis() - 30L * 24L * 60L * 60L * 1000L
                runCatching { eventDao.pruneOlderThan(thirtyDaysAgo) }
                delay(30 * 60_000L)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            runCatching {
                locationManager?.registerGnssMeasurementsCallback(gnssCallback, android.os.Handler(Looper.getMainLooper()))
                locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 120_000L, 100f, locationListener, Looper.getMainLooper())
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            displayManager?.registerDisplayListener(displayListener, android.os.Handler(Looper.getMainLooper()))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        collectorJob?.cancel()
        maintenanceJob?.cancel()
        runCatching { unregisterReceiver(screenOffReceiver) }
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        runCatching { sensorMonitor.stop() }
        runCatching { locationManager?.unregisterGnssMeasurementsCallback(gnssCallback) }
        runCatching { locationManager?.removeUpdates(locationListener) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let { cb ->
                val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                runCatching { tm?.unregisterTelephonyCallback(cb) }
            }
        }
        telephonyCallback = null
        scope.cancel()
        super.onDestroy()
    }

    private fun registerTelephonyWatchdog(eventDao: AtisEventDao) {
        if (telephonyCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener, TelephonyCallback.DisplayInfoListener {
            override fun onCallStateChanged(state: Int) {
                if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
                    scope.launch {
                        val findings = CallTappingDetector.scan(applicationContext)
                        findings.filter { it.severity == SurveillanceSeverity.CRITICAL }.forEach { f ->
                            val ev = AtisContextCorrelator.classifyCallFinding(f)
                            eventDao.insert(
                                AtisEventEntity(
                                    timestampMs = ev.timestampMs,
                                    eventType = ev.eventType,
                                    packageName = ev.packageName,
                                    classification = ev.classification.label,
                                    evidenceSource = ev.evidenceSource,
                                    detail = ev.detail,
                                    limitations = ev.limitations
                                )
                            )
                            postSecurityAlert("CALL_CONTEXT", f.title, f.detail)
                        }
                    }
                }
            }

            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                scope.launch {
                    val rf = RfAndGnssIntegrityMonitor.inspectCellAndDowngrade(applicationContext)
                    if (rf.downgradedTo2G || rf.cellIdentityJump) {
                        eventDao.insert(
                            AtisEventEntity(
                                timestampMs = System.currentTimeMillis(),
                                eventType = "RF_INTEGRITY",
                                packageName = null,
                                classification = AtisClassification.UNEXPLAINED.label,
                                evidenceSource = "TelephonyCallback",
                                detail = rf.cellSummary,
                                limitations = "Cell transition observed; verify if inside a weak-signal area."
                            )
                        )
                        postSecurityAlert("RF_INTEGRITY", "2G / Cell Tower Alert", rf.cellSummary)
                    }
                }
            }
        }
        runCatching {
            tm.registerTelephonyCallback(mainExecutor, cb)
            telephonyCallback = cb
        }
    }

    private fun postSecurityAlert(eventType: String, title: String, body: String) {
        val now = System.currentTimeMillis()
        val prev = lastAlertByType[eventType]
        if (prev != null && now - prev < 60_000L) return
        lastAlertByType[eventType] = now

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val pi = PendingIntent.getActivity(
            this,
            1,
            Intent(this, SentinelMainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("ATIS Alert: $title")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(ALERT_NOTIF_BASE + (eventType.hashCode() and 0xFF), notif)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "ATIS Live Monitor", NotificationManager.IMPORTANCE_LOW)
                )
            }
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL_ID, "ATIS Security Alerts", NotificationManager.IMPORTANCE_HIGH)
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SentinelMainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_secure)
            .setContentTitle("ATIS Live Monitor Active")
            .setContentText("Observing accessible sensor, call & GNSS signals")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.omnimonitor.sentinel.ACTION_STOP"
        private const val CHANNEL_ID = "atis_live_monitor"
        private const val ALERT_CHANNEL_ID = "atis_security_alerts"
        private const val NOTIF_ID = 5201
        private const val ALERT_NOTIF_BASE = 5300
        private const val PREFS = "omnisentinel_watch"
        private const val KEY_ENABLED = "watchdog_enabled"

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
            val svc = Intent(context, SentinelMonitorService::class.java)
            if (enabled) {
                ContextCompat.startForegroundService(context, svc)
            } else {
                context.stopService(svc)
            }
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _latestGnssResult = MutableStateFlow<GnssIntegrityResult?>(null)
        val latestGnssResult: StateFlow<GnssIntegrityResult?> = _latestGnssResult.asStateFlow()
    }
}
