package com.omnimonitor.sentinel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.GnssMeasurementsEvent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    private var locationManager: LocationManager? = null
    private var lastClockDiscontinuity: Int? = null
    private var lastGnssSampleMs: Long = 0L

    private val gnssCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(eventArgs: GnssMeasurementsEvent) {
            val now = System.currentTimeMillis()
            if (now - lastGnssSampleMs < 15_000L) return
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
            var lastSeenTs = 0L
            sensorMonitor.events.collect { list ->
                val latest = list.firstOrNull() ?: return@collect
                if (latest.timestampMs <= lastSeenTs) return@collect
                lastSeenTs = latest.timestampMs

                val callFindings = CallTappingDetector.scan(applicationContext)
                val callActive = callFindings.any { it.severity == SurveillanceSeverity.CRITICAL }
                val fgPkg = AtisContextCorrelator.resolveForegroundPackage(applicationContext, latest.timestampMs)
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
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            runCatching {
                locationManager?.registerGnssMeasurementsCallback(gnssCallback, android.os.Handler(Looper.getMainLooper()))
                locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 30_000L, 50f, locationListener, Looper.getMainLooper())
            }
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
        runCatching { sensorMonitor.stop() }
        runCatching { locationManager?.unregisterGnssMeasurementsCallback(gnssCallback) }
        runCatching { locationManager?.removeUpdates(locationListener) }
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "ATIS Live Monitor", NotificationManager.IMPORTANCE_LOW)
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
        private const val NOTIF_ID = 5201

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _latestGnssResult = MutableStateFlow<GnssIntegrityResult?>(null)
        val latestGnssResult: StateFlow<GnssIntegrityResult?> = _latestGnssResult.asStateFlow()
    }
}
