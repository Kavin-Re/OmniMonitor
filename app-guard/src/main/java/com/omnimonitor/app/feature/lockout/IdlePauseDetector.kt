package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.os.PowerManager
import android.content.pm.ApplicationInfo
import kotlin.math.sqrt

/**
 * Detects when a non-media limited game has been left open and untouched on a flat surface
 * (zero Accessibility UI activity from that app AND physically motionless for >= [IDLE_THRESHOLD_MS]).
 *
 * Off by default. Requires both a live Accessibility watcher and live accelerometer readings so it
 * never pauses when detectors are disabled or silent. Instead of silently granting free time for
 * stand/controller play, callers show a 10-second "Still playing?" check before the game is
 * marked as left alone. Any touch or movement in the game, and leaving that page, takes the mark away again.
 */
object IdlePauseDetector {

    private const val PREFS_NAME = "omnimonitor_guard_idle_pause"
    private const val KEY_ENABLED = "idle_pause_enabled"

    const val IDLE_THRESHOLD_MS = 120_000L
    const val MOTION_DELTA_THRESHOLD = 0.35f
    const val MOTION_ANCHOR_WINDOW_MS = 1_000L
    const val SNOOZE_AFTER_ACTIVE_CONFIRM_MS = 15L * 60_000L

    /** An older sample says nothing: a sensor that went silent looks the same as a phone that lies still. */
    const val SENSOR_FRESH_MS = 5_000L

    private val VIDEO_STREAMING_PACKAGES = setOf(
        "org.schabi.newpipe",
        "app.rvx.android.youtube",
        "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient",
        "com.disney.disneyplus",
        "com.google.android.videos",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "tv.twitch.android.app",
        "com.hulu.plus",
        "com.crunchyroll.crunchyroid"
    )

    private val VIDEO_PACKAGE_SUBSTRINGS = listOf(
        "newpipe", "libretube", "pipepipe", "grayjay", "netflix", "twitch"
    )

    private val lock = Any()

    @Volatile
    private var lastUiActivityElapsedMs: Long = 0L

    @Volatile
    private var lastMotionElapsedMs: Long = 0L

    @Volatile
    private var anchorX: Float? = null

    @Volatile
    private var anchorY: Float? = null

    @Volatile
    private var anchorZ: Float? = null

    @Volatile
    private var anchorElapsedMs: Long = 0L

    @Volatile
    private var lastSampleElapsedMs: Long? = null

    /** The game nobody answered for. Null as soon as somebody plays or leaves the page that asked. */
    @Volatile
    private var confirmedIdlePackage: String? = null

    /** When each game may be asked about again. The question itself covers the game, so that must not clear it. */
    private val snoozedUntilElapsedMs = mutableMapOf<String, Long>()

    @Volatile
    private var registeredPackage: String? = null

    @Volatile
    private var sensorManager: SensorManager? = null

    @Volatile
    private var registeredListener: SensorEventListener? = null

    fun isEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) {
            reset()
        }
    }

    fun isExcludedPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        if (packageName.startsWith("webgame:")) return true
        if (SharedAppSessionManager.isSharedTarget(packageName)) return true
        if (UrlBarGamingWatcher.isBrowser(packageName)) return true
        if (packageName in VIDEO_STREAMING_PACKAGES) return true
        val lower = packageName.lowercase()
        return VIDEO_PACKAGE_SUBSTRINGS.any { it in lower }
    }

    /** Only what Android or its maker calls a game. Anything else may play a video, which needs no touch. */
    fun canBeLeftIdle(context: Context, packageName: String?): Boolean {
        if (packageName == null || isExcludedPackage(packageName)) return false
        if (GameClassifier.isSuggestedGame(packageName)) return true
        return runCatching { context.packageManager.getApplicationInfo(packageName, 0).category }.getOrNull() ==
            ApplicationInfo.CATEGORY_GAME
    }

    fun recordUiInteraction(
        packageName: String?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        val active = registeredPackage
        if (packageName.isNullOrBlank() || (active != null && packageName != active)) return
        lastUiActivityElapsedMs = nowElapsedMs
        if (active != null) confirmedIdlePackage = null
    }

    fun recordMotion(x: Float, y: Float, z: Float, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        synchronized(lock) {
            lastSampleElapsedMs = nowElapsedMs
            val ax = anchorX
            val ay = anchorY
            val az = anchorZ
            if (ax == null || ay == null || az == null) {
                anchorX = x
                anchorY = y
                anchorZ = z
                anchorElapsedMs = nowElapsedMs
                lastMotionElapsedMs = nowElapsedMs
                return
            }
            val dx = x - ax
            val dy = y - ay
            val dz = z - az
            val delta = sqrt(dx * dx + dy * dy + dz * dz)
            if (delta > MOTION_DELTA_THRESHOLD) {
                lastMotionElapsedMs = nowElapsedMs
                confirmedIdlePackage = null
                anchorX = x
                anchorY = y
                anchorZ = z
                anchorElapsedMs = nowElapsedMs
            } else if (nowElapsedMs - anchorElapsedMs >= MOTION_ANCHOR_WINDOW_MS) {
                anchorX = x
                anchorY = y
                anchorZ = z
                anchorElapsedMs = nowElapsedMs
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
                anchorX = null
                anchorY = null
                anchorZ = null
                anchorElapsedMs = nowElapsedMs
                lastSampleElapsedMs = null
                confirmedIdlePackage = null
            }
            unregisterSensorLocked()
            // The screen may have gone off while this look at the phone was under way. Then nothing would turn it off again.
            if (context.getSystemService(PowerManager::class.java)?.isInteractive == false) return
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

    fun isIdlePromptDue(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        activePackage: String?,
        hasLiveAccessibility: Boolean
    ): Boolean {
        if (!isEnabled(context)) return false
        return isIdlePromptDue(
            nowElapsedMs = nowElapsedMs,
            activePackage = activePackage,
            hasLiveAccessibility = hasLiveAccessibility
        )
    }

    fun isIdlePromptDue(
        nowElapsedMs: Long,
        activePackage: String?,
        hasLiveAccessibility: Boolean = true
    ): Boolean {
        val lastSample = lastSampleElapsedMs
        if (!hasLiveAccessibility || lastSample == null || nowElapsedMs - lastSample > SENSOR_FRESH_MS) return false
        if (activePackage == null || confirmedIdlePackage == activePackage) return false
        if (nowElapsedMs < synchronized(lock) { snoozedUntilElapsedMs[activePackage] ?: 0L }) return false
        if (isExcludedPackage(activePackage)) return false
        val active = registeredPackage
        if (active != null && activePackage != active) return false
        val lastUi = lastUiActivityElapsedMs
        val lastMotion = lastMotionElapsedMs
        if (lastUi <= 0L || lastMotion <= 0L) return false
        return (nowElapsedMs - lastUi) >= IDLE_THRESHOLD_MS &&
            (nowElapsedMs - lastMotion) >= IDLE_THRESHOLD_MS
    }

    fun snoozeAfterActiveConfirm(packageName: String, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        synchronized(lock) {
            confirmedIdlePackage = null
            snoozedUntilElapsedMs[packageName] = nowElapsedMs + SNOOZE_AFTER_ACTIVE_CONFIRM_MS
            lastUiActivityElapsedMs = nowElapsedMs
            lastMotionElapsedMs = nowElapsedMs
        }
    }

    /** Call only while the page that asked is in front. Does nothing when another game is being played by now. */
    fun markConfirmedIdle(packageName: String) {
        synchronized(lock) {
            if (registeredPackage == null || registeredPackage == packageName) confirmedIdlePackage = packageName
        }
    }

    fun clearConfirmedIdle(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        synchronized(lock) {
            confirmedIdlePackage = null
            lastUiActivityElapsedMs = nowElapsedMs
            lastMotionElapsedMs = nowElapsedMs
        }
    }

    fun isPhoneLeftIdle(
        context: Context,
        activePackage: String?
    ): Boolean {
        if (!isEnabled(context)) return false
        return activePackage != null && confirmedIdlePackage == activePackage && !isExcludedPackage(activePackage)
    }

    fun reset(nowElapsedMs: Long = 0L) {
        synchronized(lock) {
            unregisterSensorLocked()
            lastUiActivityElapsedMs = nowElapsedMs
            lastMotionElapsedMs = nowElapsedMs
            anchorX = null
            anchorY = null
            anchorZ = null
            anchorElapsedMs = nowElapsedMs
            lastSampleElapsedMs = null
            confirmedIdlePackage = null
            snoozedUntilElapsedMs.clear()
            registeredPackage = null
        }
    }

    private fun unregisterSensor() {
        synchronized(lock) {
            unregisterSensorLocked()
            confirmedIdlePackage = null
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
