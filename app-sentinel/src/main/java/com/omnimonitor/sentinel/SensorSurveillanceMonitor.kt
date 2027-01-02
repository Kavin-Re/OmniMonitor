package com.omnimonitor.sentinel

import android.app.KeyguardManager
import android.content.Context
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class SurveillanceSeverity { INFO, WARNING, CRITICAL }

data class SensorActivationEvent(
    val timestampMs: Long,
    val sensorType: String, // "CAMERA", "MICROPHONE", "SCREEN_CAPTURE"
    val detail: String,
    val screenInteractive: Boolean,
    val attributedPackage: String?,
    val severity: SurveillanceSeverity,
    val foregroundPackage: String? = null,
    val isClientSilenced: Boolean = false
)

data class SensorUseEnded(val sensorType: String, val packageName: String, val durationMs: Long)

/**
 * Reports each camera, microphone and screen capture once when it starts, and again when a running recording becomes
 * more serious: Android stops muting it, or the screen turns off. App names need Shizuku.
 */
class SensorSurveillanceMonitor(private val context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private val handler = Handler(Looper.getMainLooper())

    private val _events = MutableStateFlow<List<SensorActivationEvent>>(emptyList())
    val events: StateFlow<List<SensorActivationEvent>> = _events.asStateFlow()

    private val _newEvents = MutableSharedFlow<SensorActivationEvent>(extraBufferCapacity = 64)
    val newEvents: SharedFlow<SensorActivationEvent> = _newEvents.asSharedFlow()

    private val _ended = MutableSharedFlow<SensorUseEnded>(extraBufferCapacity = 64)
    val ended: SharedFlow<SensorUseEnded> = _ended.asSharedFlow()

    private val _attribution = MutableStateFlow(ShizukuAttributionSnapshot())
    val attribution: StateFlow<ShizukuAttributionSnapshot> = _attribution.asStateFlow()

    private var registered = false
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val openCameras = ConcurrentHashMap<String, Long>()
    private val openMics = OpenMicrophones()
    private val captureWatch = ScreenCaptureWatch()

    /** The app behind each open camera or audio session, for the length of its use. */
    private val owners = ConcurrentHashMap<String, String>()

    private val cameraCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            val startedMs = openCameras.remove(cameraId) ?: return
            useEnded("CAMERA", "camera:$cameraId", startedMs)
        }

        override fun onCameraUnavailable(cameraId: String) {
            val nowMs = System.currentTimeMillis()
            if (openCameras.putIfAbsent(cameraId, nowMs) != null) return
            val interactive = isInteractive()
            val lockNote = when {
                !interactive -> " while SCREEN OFF"
                keyguardManager?.isKeyguardLocked == true -> " on lockscreen (Face Unlock check likely)"
                else -> ""
            }
            ioScope.launch {
                val pkg = refreshShizukuAttribution().cameraPackage(cameraId)
                pkg?.let { owners["camera:$cameraId"] = it }
                recordEvent(
                    SensorActivationEvent(
                        timestampMs = nowMs,
                        sensorType = "CAMERA",
                        detail = "Camera $cameraId opened$lockNote",
                        screenInteractive = interactive,
                        attributedPackage = pkg,
                        severity = if (interactive) SurveillanceSeverity.INFO else SurveillanceSeverity.CRITICAL,
                        foregroundPackage = AtisContextCorrelator.resolveForegroundPackage(context, nowMs)
                    )
                )
            }
        }
    }

    private val audioCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = recordingsChanged(configs.orEmpty())
    }

    /** Call when the screen turns off: a recording that goes on in the dark is an event of its own. */
    fun onScreenOff() {
        handler.post { recordingsChanged(activeRecordings(), screenOn = false) }
    }

    private fun activeRecordings(): List<AudioRecordingConfiguration> =
        runCatching { audioManager?.activeRecordingConfigurations }.getOrNull().orEmpty()

    private fun recordingsChanged(configs: List<AudioRecordingConfiguration>, screenOn: Boolean = isInteractive()) {
        val nowMs = System.currentTimeMillis()
        val change = openMics.update(configs.map { OpenMicrophones.Mic(it.clientAudioSessionId, it.clientAudioSource, it.isClientSilenced) }, screenOn, nowMs)
        change.ended.forEach { (session, startedMs) -> useEnded("MICROPHONE", "mic:$session", startedMs) }
        if (change.toReport.isEmpty()) return
        ioScope.launch {
            val attribution = refreshShizukuAttribution()
            val foreground = AtisContextCorrelator.resolveForegroundPackage(context, nowMs)
            for (mic in change.toReport) {
                val pkg = attribution.micPackage(mic.sessionId)
                pkg?.let { owners["mic:${mic.sessionId}"] = it }
                recordEvent(
                    SensorActivationEvent(
                        timestampMs = nowMs,
                        sensorType = "MICROPHONE",
                        detail = "${humanAudioSourceDescription(mic.source)} (${audioSourceLabel(mic.source)}, session=${mic.sessionId})" +
                            (if (mic.silenced) " [silenced by Android]" else "") + (if (screenOn) "" else " while SCREEN OFF"),
                        screenInteractive = screenOn,
                        attributedPackage = pkg,
                        severity = if (!screenOn && !mic.silenced) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.WARNING,
                        foregroundPackage = foreground,
                        isClientSilenced = mic.silenced
                    )
                )
            }
        }
    }

    private fun useEnded(sensorType: String, key: String, startedMs: Long) {
        val pkg = owners.remove(key) ?: return
        _ended.tryEmit(SensorUseEnded(sensorType, pkg, (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)))
    }

    private fun isInteractive() = powerManager?.isInteractive ?: true

    fun start() {
        if (registered) return
        registered = true
        runCatching { cameraManager?.registerAvailabilityCallback(cameraCallback, handler) }
        runCatching { audioManager?.registerAudioRecordingCallback(audioCallback, handler) }
        // Android reports changes only, so a recording that runs already would stay unseen until the next one.
        handler.post { if (registered) recordingsChanged(activeRecordings()) }
        ioScope.launch { refreshShizukuAttribution() }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { cameraManager?.unregisterAvailabilityCallback(cameraCallback) }
        runCatching { audioManager?.unregisterAudioRecordingCallback(audioCallback) }
        ioScope.coroutineContext.cancelChildren()
        openCameras.clear()
        openMics.clear()
        owners.clear()
        captureWatch.clear()
    }

    fun refreshShizukuAttribution(): ShizukuAttributionSnapshot {
        val now = if (ShizukuShellExecutor.isShizukuAvailable()) SensorAttribution.read(ShizukuShellExecutor::run) else ShizukuAttributionSnapshot()
        _attribution.value = now
        captureSeen(now.screenCapturePackage, now.shizukuAvailable)
        return now
    }

    /** Call each minute while the screen is on, and when a display comes or goes. */
    fun checkScreenCapture() {
        ioScope.launch {
            val available = ShizukuShellExecutor.isShizukuAvailable()
            val result = if (available) ShizukuShellExecutor.run(SensorAttribution.PROJECTION_COMMAND) else null
            val readable = result?.first == 0
            val capturing = result?.takeIf { readable }?.let { SensorAttribution.parseScreenCapture(it.second) }
            _attribution.update { it.copy(screenCapturePackage = capturing, shizukuAvailable = available) }
            captureSeen(capturing, readable)
        }
    }

    private fun captureSeen(packageName: String?, readable: Boolean) {
        for (change in captureWatch.update(packageName, readable, System.currentTimeMillis())) {
            if (change is ScreenCaptureWatch.Change.Ended) {
                _ended.tryEmit(SensorUseEnded(SensorEventRecorder.SCREEN_CAPTURE, change.packageName, change.durationMs))
                continue
            }
            val capturing = (change as ScreenCaptureWatch.Change.Started).packageName
            val interactive = isInteractive()
            recordEvent(
                SensorActivationEvent(
                    timestampMs = System.currentTimeMillis(),
                    sensorType = SensorEventRecorder.SCREEN_CAPTURE,
                    detail = "$capturing captures the screen",
                    screenInteractive = interactive,
                    attributedPackage = capturing,
                    severity = if (interactive) SurveillanceSeverity.WARNING else SurveillanceSeverity.CRITICAL
                )
            )
        }
    }

    private fun recordEvent(event: SensorActivationEvent) {
        _events.update { prev -> (listOf(event) + prev).take(150) }
        _newEvents.tryEmit(event)
    }

    companion object {
        fun humanAudioSourceDescription(source: Int): String = when (source) {
            MediaRecorder.AudioSource.DEFAULT -> "Default microphone"
            MediaRecorder.AudioSource.MIC -> "Standard microphone"
            MediaRecorder.AudioSource.VOICE_UPLINK,
            MediaRecorder.AudioSource.VOICE_DOWNLINK,
            MediaRecorder.AudioSource.VOICE_CALL -> "Internal call audio stream"
            MediaRecorder.AudioSource.CAMCORDER -> "Video-recording microphone"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "Voice assistant / dictation mic"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "Voice or video call microphone"
            MediaRecorder.AudioSource.UNPROCESSED -> "Raw unprocessed microphone"
            MediaRecorder.AudioSource.VOICE_PERFORMANCE -> "Low-latency audio microphone"
            else -> "Audio capture (source $source)"
        }

        fun audioSourceLabel(source: Int): String = when (source) {
            1 -> "MIC"
            2 -> "VOICE_UPLINK"
            3 -> "VOICE_DOWNLINK"
            4 -> "VOICE_CALL"
            5 -> "CAMCORDER"
            6 -> "VOICE_RECOGNITION"
            7 -> "VOICE_COMMUNICATION"
            else -> "SOURCE_$source"
        }
    }
}

/** Android reports the full list of recordings on every change. This picks out what is new about it. */
internal class OpenMicrophones {
    data class Mic(val sessionId: Int, val source: Int, val silenced: Boolean)
    data class Change(val toReport: List<Mic>, val ended: List<Pair<Int, Long>>)
    private data class Open(val mic: Mic, val screenOn: Boolean, val startedMs: Long)

    private val open = mutableMapOf<Int, Open>()

    @Synchronized
    fun update(active: List<Mic>, screenOn: Boolean, nowMs: Long): Change {
        val gone = open.keys - active.map { it.sessionId }.toSet()
        val ended = gone.map { it to open.remove(it)!!.startedMs }
        val toReport = active.filter { mic ->
            val before = open[mic.sessionId]
            open[mic.sessionId] = Open(mic, screenOn, before?.startedMs ?: nowMs)
            before == null || (!mic.silenced && (before.mic.silenced || (before.screenOn && !screenOn)))
        }
        return Change(toReport, ended)
    }

    @Synchronized
    fun clear() = open.clear()
}
