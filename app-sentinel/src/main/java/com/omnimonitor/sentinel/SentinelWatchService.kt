package com.omnimonitor.sentinel

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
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

object SentinelWatchdogRuntime {
    private const val PREFS = "omnisentinel_watch"
    private const val KEY_ENABLED = "watchdog_enabled"

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    internal fun setRunning(running: Boolean) {
        _isRunning.value = running
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        val intent = Intent(context, SentinelWatchService::class.java)
        if (enabled) {
            ContextCompat.startForegroundService(context, intent)
        } else {
            context.stopService(intent)
        }
    }
}

/**
 * Background 24/7 ATIS watchdog (specialUse foreground service).
 * Keeps Camera/Mic callbacks, TelephonyCallback (call-tapping & 2G downgrade), and DB retention
 * running even when the UI is closed or the screen is off.
 */
class SentinelWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var sensorMonitor: SensorSurveillanceMonitor
    private var collectorJob: Job? = null
    private var maintenanceJob: Job? = null
    private var telephonyCallback: Any? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        sensorMonitor = SensorSurveillanceMonitor(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SentinelMainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_secure)
            .setContentTitle("ATIS Watchdog Active")
            .setContentText("Monitoring screen-off mic/camera, calls, and cell downgrades")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingOpen)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)

        SentinelWatchdogRuntime.setRunning(true)
        sensorMonitor.start()
        startEventCollector()
        registerTelephonyWatchdog()
        startMaintenanceLoop()
        return START_STICKY
    }

    private fun startEventCollector() {
        if (collectorJob?.isActive == true) return
        val dao = SentinelDatabase.getInstance(applicationContext).atisEventDao()
        collectorJob = scope.launch {
            sensorMonitor.newEvents.collect { latest ->
                val callActive = CallTappingDetector.scan(applicationContext)
                    .any { it.severity == SurveillanceSeverity.CRITICAL }
                val classified = AtisContextCorrelator.classifySensorEvent(
                    event = latest,
                    isCallActive = callActive,
                    foregroundPackage = latest.foregroundPackage,
                    shizukuAvailable = sensorMonitor.attribution.value.shizukuAvailable
                )
                dao.insert(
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
    }

    private fun registerTelephonyWatchdog() {
        if (telephonyCallback != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return

        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        val dao = SentinelDatabase.getInstance(applicationContext).atisEventDao()
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener, TelephonyCallback.DisplayInfoListener {
            override fun onCallStateChanged(state: Int) {
                if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
                    scope.launch {
                        val findings = CallTappingDetector.scan(applicationContext)
                        findings.filter { it.severity != SurveillanceSeverity.INFO }.forEach { f ->
                            val ev = AtisContextCorrelator.classifyCallFinding(f)
                            dao.insert(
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
                        }
                    }
                }
            }

            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                scope.launch {
                    val rf = RfAndGnssIntegrityMonitor.inspectCellAndDowngrade(applicationContext)
                    if (rf.downgradedTo2G || rf.cellIdentityJump) {
                        dao.insert(
                            AtisEventEntity(
                                timestampMs = System.currentTimeMillis(),
                                eventType = "RF_INTEGRITY",
                                packageName = null,
                                classification = AtisClassification.UNEXPLAINED.label,
                                evidenceSource = "TelephonyCallback",
                                detail = rf.cellSummary,
                                limitations = "Cell network transition observed; verify if inside a weak-signal area."
                            )
                        )
                    }
                }
            }
        }
        runCatching {
            tm.registerTelephonyCallback(mainExecutor, cb)
            telephonyCallback = cb
        }
    }

    private fun startMaintenanceLoop() {
        if (maintenanceJob?.isActive == true) return
        val dao = SentinelDatabase.getInstance(applicationContext).atisEventDao()
        maintenanceJob = scope.launch {
            while (isActive) {
                val thirtyDaysAgo = System.currentTimeMillis() - 30L * 24L * 60L * 60L * 1000L
                runCatching { dao.pruneOlderThan(thirtyDaysAgo) }
                delay(30 * 60_000L)
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "ATIS 24/7 Watchdog", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    override fun onDestroy() {
        SentinelWatchdogRuntime.setRunning(false)
        sensorMonitor.stop()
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

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.omnimonitor.sentinel.STOP_WATCHDOG"
        private const val CHANNEL_ID = "atis_watchdog_channel"
        private const val NOTIF_ID = 4102
    }
}
