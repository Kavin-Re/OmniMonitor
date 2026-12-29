package com.omnimonitor.sentinel

import android.content.Context
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class SurveillanceSeverity { INFO, WARNING, CRITICAL }

data class SensorActivationEvent(
    val timestampMs: Long,
    val sensorType: String, // "CAMERA", "MICROPHONE", "SCREEN_CAPTURE"
    val detail: String,
    val screenInteractive: Boolean,
    val attributedPackage: String?,
    val severity: SurveillanceSeverity
)

data class ShizukuAttributionSnapshot(
    val cameraClients: List<String> = emptyList(),
    val audioClients: List<String> = emptyList(),
    val mediaProjectionActive: List<String> = emptyList(),
    val appOpsActive: List<String> = emptyList(),
    val shizukuAvailable: Boolean = false
)

/**
 * Monitors live camera availability, microphone recording callbacks, screen-OFF activations,
 * and optional Shizuku dumpsys attribution (`media.camera`, `media.audio_flinger`, `appops`, `media_projection`).
 */
class SensorSurveillanceMonitor(private val context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val handler = Handler(Looper.getMainLooper())

    private val _events = MutableStateFlow<List<SensorActivationEvent>>(emptyList())
    val events: StateFlow<List<SensorActivationEvent>> = _events.asStateFlow()

    private val _attribution = MutableStateFlow(ShizukuAttributionSnapshot())
    val attribution: StateFlow<ShizukuAttributionSnapshot> = _attribution.asStateFlow()

    private var registered = false

    private val cameraCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            val interactive = powerManager?.isInteractive ?: true
            val attr = if (ShizukuShellExecutor.isShizukuAvailable()) {
                refreshShizukuAttribution().cameraClients.firstOrNull()
            } else null
            recordEvent(
                SensorActivationEvent(
                    timestampMs = System.currentTimeMillis(),
                    sensorType = "CAMERA",
                    detail = "Camera $cameraId opened" + if (!interactive) " while SCREEN OFF" else "",
                    screenInteractive = interactive,
                    attributedPackage = attr,
                    severity = if (!interactive) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.INFO
                )
            )
        }
    }

    private val audioCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val active = configs.orEmpty()
            if (active.isEmpty()) return
            val interactive = powerManager?.isInteractive ?: true
            val attr = if (ShizukuShellExecutor.isShizukuAvailable()) {
                refreshShizukuAttribution().audioClients.firstOrNull()
            } else null
            active.forEach { cfg ->
                val srcName = audioSourceLabel(cfg.clientAudioSource)
                recordEvent(
                    SensorActivationEvent(
                        timestampMs = System.currentTimeMillis(),
                        sensorType = "MICROPHONE",
                        detail = "Audio capture ($srcName, session=${cfg.clientAudioSessionId})" +
                            if (!interactive) " while SCREEN OFF" else "",
                        screenInteractive = interactive,
                        attributedPackage = attr,
                        severity = if (!interactive) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.WARNING
                    )
                )
            }
        }
    }

    fun start() {
        if (registered) return
        registered = true
        runCatching { cameraManager?.registerAvailabilityCallback(cameraCallback, handler) }
        runCatching { audioManager?.registerAudioRecordingCallback(audioCallback, handler) }
        refreshShizukuAttribution()
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { cameraManager?.unregisterAvailabilityCallback(cameraCallback) }
        runCatching { audioManager?.unregisterAudioRecordingCallback(audioCallback) }
    }

    fun refreshShizukuAttribution(): ShizukuAttributionSnapshot {
        if (!ShizukuShellExecutor.isShizukuAvailable()) {
            val snap = ShizukuAttributionSnapshot(shizukuAvailable = false)
            _attribution.value = snap
            return snap
        }
        val camOut = ShizukuShellExecutor.run("dumpsys media.camera | grep -iE 'Client|package' | head -n 12").second
        val audOut = ShizukuShellExecutor.run("dumpsys media.audio_flinger | grep -iE 'package|RecordThread|uid' | head -n 16").second
        val projOut = ShizukuShellExecutor.run("dumpsys media_projection | head -n 12").second
        val opsOut = ShizukuShellExecutor.run("dumpsys appops | grep -iE 'RECORD_AUDIO|CAMERA|PROJECT_MEDIA' | grep -i 'running' | head -n 16").second

        val snap = ShizukuAttributionSnapshot(
            cameraClients = parseNonBlankLines(camOut),
            audioClients = parseNonBlankLines(audOut),
            mediaProjectionActive = parseNonBlankLines(projOut),
            appOpsActive = parseNonBlankLines(opsOut),
            shizukuAvailable = true
        )
        _attribution.value = snap
        if (snap.mediaProjectionActive.any { it.contains("active", ignoreCase = true) || it.contains("uid", ignoreCase = true) }) {
            val interactive = powerManager?.isInteractive ?: true
            recordEvent(
                SensorActivationEvent(
                    timestampMs = System.currentTimeMillis(),
                    sensorType = "SCREEN_CAPTURE",
                    detail = "Active MediaProjection session detected",
                    screenInteractive = interactive,
                    attributedPackage = snap.mediaProjectionActive.firstOrNull(),
                    severity = if (!interactive) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.WARNING
                )
            )
        }
        return snap
    }

    private fun recordEvent(event: SensorActivationEvent) {
        _events.update { prev -> (listOf(event) + prev).take(150) }
    }

    companion object {
        fun parseNonBlankLines(raw: String): List<String> =
            raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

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
