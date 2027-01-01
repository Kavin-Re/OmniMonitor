package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Detects when a non-media limited game has been left open and untouched on a flat surface
 * (zero Accessibility UI activity AND physically motionless for >= [IDLE_THRESHOLD_MS]).
 *
 * Media/shared targets (YouTube, Spotify, etc.) and web browsers are excluded because users
 * routinely watch video or read without touching the screen or moving the phone.
 */
object IdlePauseDetector {

    private const val PREFS_NAME = "omnimonitor_guard_idle_pause"
    private const val KEY_ENABLED = "idle_pause_enabled"

    const val IDLE_THRESHOLD_MS = 120_000L
    const val MOTION_DELTA_THRESHOLD = 0.35f

    private val lock = Any()

    @Volatile
    private var lastUiActivityElapsedMs: Long = 0L

    @Volatile
    private var lastMotionElapsedMs: Long = 0L

    @Volatile
    private var lastX: Float? = null

    @Volatile
    private var lastY: Float? = null

    @Volatile
    private var lastZ: Float? = null

    @Volatile
    private var registeredPackage: String? = null

    @Volatile
    private var sensorManager: SensorManager? = null

    @Volatile
    private var registeredListener: SensorEventListener? = null

    fun isEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) {
            unregisterSensor()
        }
    }

    fun isExcludedPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        return SharedAppSessionManager.isSharedTarget(packageName) ||
            UrlBarGamingWatcher.isBrowser(packageName)
    }

    fun recordUiInteraction(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        lastUiActivityElapsedMs = nowElapsedMs
    }

    fun recordMotion(x: Float, y: Float, z: Float, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        synchronized(lock) {
            val px = lastX
            val py = lastY
            val pz = lastZ
            lastX = x
            lastY = y
            lastZ = z
            if (px == null || py == null || pz == null) {
                lastMotionElapsedMs = nowElapsedMs
                return
            }
            val dx = x - px
            val dy = y - py
            val dz = z - pz
            val delta = sqrt(dx * dx + dy * dy + dz * dz)
            if (delta > MOTION_DELTA_THRESHOLD) {
                lastMotionElapsedMs = nowElapsedMs
            }
        }
    }

    fun setForegroundGame(
        context: Context,
        activePackage: String?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        if (!isEnabled(context) || activePackage.isNullOrBlank() || isExcludedPackage(activePackage)) {
            unregisterSensor()
            return
        }
        synchronized(lock) {
            if (registeredPackage == activePackage && registeredListener != null) {
                return
            }
            if (registeredPackage != activePackage) {
                lastUiActivityElapsedMs = nowElapsedMs
                lastMotionElapsedMs = nowElapsedMs
                lastX = null
                lastY = null
                lastZ = null
            }
            unregisterSensorLocked()
            val sm = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sm == null || accel == null) {
                registeredPackage = activePackage
                return
            }
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val values = event?.values ?: return
                    if (values.size >= 3) {
                        recordMotion(values[0], values[1], values[2])
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            val ok = sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_NORMAL)
            if (ok) {
                sensorManager = sm
                registeredListener = listener
                registeredPackage = activePackage
            }
        }
    }

    fun isPhoneLeftIdle(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        activePackage: String?
    ): Boolean {
        if (!isEnabled(context)) return false
        return isPhoneLeftIdle(nowElapsedMs = nowElapsedMs, activePackage = activePackage)
    }

    fun isPhoneLeftIdle(
        nowElapsedMs: Long,
        activePackage: String?
    ): Boolean {
        if (isExcludedPackage(activePackage)) return false
        val lastUi = lastUiActivityElapsedMs
        val lastMotion = lastMotionElapsedMs
        if (lastUi <= 0L || lastMotion <= 0L) return false
        val uiIdleMs = nowElapsedMs - lastUi
        val motionIdleMs = nowElapsedMs - lastMotion
        return uiIdleMs >= IDLE_THRESHOLD_MS && motionIdleMs >= IDLE_THRESHOLD_MS
    }

    fun reset(nowElapsedMs: Long = 0L) {
        synchronized(lock) {
            unregisterSensorLocked()
            lastUiActivityElapsedMs = nowElapsedMs
            lastMotionElapsedMs = nowElapsedMs
            lastX = null
            lastY = null
            lastZ = null
            registeredPackage = null
        }
    }

    private fun unregisterSensor() {
        synchronized(lock) {
            unregisterSensorLocked()
            registeredPackage = null
        }
    }

    private fun unregisterSensorLocked() {
        val sm = sensorManager
        val listener = registeredListener
        if (sm != null && listener != null) {
            runCatching { sm.unregisterListener(listener) }
        }
        sensorManager = null
        registeredListener = null
    }
}
