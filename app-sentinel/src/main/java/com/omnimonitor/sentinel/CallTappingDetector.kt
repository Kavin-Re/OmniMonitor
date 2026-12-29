package com.omnimonitor.sentinel

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor

data class CallTappingFinding(
    val timestampMs: Long,
    val title: String,
    val detail: String,
    val severity: SurveillanceSeverity,
    val suspiciousPackages: List<String>
)

data class ActiveAudioCaptureInfo(
    val audioSource: Int,
    val packageName: String?,
    val isSilenced: Boolean = false
)

/**
 * Detects potential call-tapping / silent call recording by checking:
 * 1) Non-dialer audio captures (`VOICE_CALL`, `VOICE_UPLINK`, `VOICE_DOWNLINK`, `VOICE_COMMUNICATION`, `MIC`)
 *    during `CALL_STATE_OFFHOOK` or VoIP (`AudioManager.MODE_IN_COMMUNICATION`).
 * 2) Active non-system AccessibilityServices enabled during an active call.
 */
object CallTappingDetector {
    private val SENSITIVE_CALL_SOURCES = setOf(
        MediaRecorder.AudioSource.DEFAULT,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.VOICE_UPLINK,
        MediaRecorder.AudioSource.VOICE_DOWNLINK,
        MediaRecorder.AudioSource.VOICE_CALL,
        MediaRecorder.AudioSource.CAMCORDER,
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.UNPROCESSED,
        MediaRecorder.AudioSource.VOICE_PERFORMANCE
    )

    fun scan(context: Context): List<CallTappingFinding> {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        val a11y = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager

        val hasPhonePerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        @Suppress("DEPRECATION")
        val callState = if (hasPhonePerm && tm != null) runCatching { tm.callState }.getOrDefault(TelephonyManager.CALL_STATE_IDLE) else TelephonyManager.CALL_STATE_IDLE
        val inVoip = am?.mode == AudioManager.MODE_IN_COMMUNICATION || am?.mode == AudioManager.MODE_IN_CALL
        val isCallActive = (callState == TelephonyManager.CALL_STATE_OFFHOOK) || inVoip

        val defaultDialer = runCatching { telecom?.defaultDialerPackage }.getOrNull()
        val shizukuAudioPkg = if (ShizukuShellExecutor.isShizukuAvailable()) {
            val raw = ShizukuShellExecutor.run("dumpsys media.audio_flinger | grep -iE 'package|RecordThread' | head -n 8").second
            SensorSurveillanceMonitor.parseNonBlankLines(raw)
                .mapNotNull { SensorSurveillanceMonitor.extractPackageName(it) }
                .firstOrNull()
        } else null

        val captures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && am != null) {
            runCatching {
                am.activeRecordingConfigurations.map { cfg ->
                    val silenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cfg.isClientSilenced else false
                    ActiveAudioCaptureInfo(cfg.clientAudioSource, shizukuAudioPkg, isSilenced = silenced)
                }
            }.getOrDefault(emptyList())
        } else emptyList()

        val nonSystemA11y = runCatching {
            a11y?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
                .mapNotNull { info ->
                    val appInfo = info.resolveInfo?.serviceInfo?.applicationInfo ?: return@mapNotNull null
                    val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    if (!isSystem) appInfo.packageName else null
                }
                .distinct()
        }.getOrDefault(emptyList())

        return evaluate(
            isCallActive = isCallActive,
            defaultDialerPackage = defaultDialer,
            activeCaptures = captures,
            nonSystemAccessibilityPackages = nonSystemA11y
        )
    }

    fun evaluate(
        isCallActive: Boolean,
        defaultDialerPackage: String?,
        activeCaptures: List<ActiveAudioCaptureInfo>,
        nonSystemAccessibilityPackages: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): List<CallTappingFinding> {
        val findings = mutableListOf<CallTappingFinding>()

        if (isCallActive) {
            val suspiciousAudio = activeCaptures.filter { cap ->
                cap.audioSource in SENSITIVE_CALL_SOURCES &&
                    (cap.packageName == null || cap.packageName != defaultDialerPackage)
            }
            if (suspiciousAudio.isNotEmpty()) {
                val pkgs = suspiciousAudio.mapNotNull { it.packageName }.distinct()
                findings += CallTappingFinding(
                    timestampMs = nowMs,
                    title = "Active Audio Capture During Call",
                    detail = "Detected ${suspiciousAudio.size} sensitive audio stream(s) (${suspiciousAudio.joinToString { SensorSurveillanceMonitor.audioSourceLabel(it.audioSource) }}) while call/VoIP is active.",
                    severity = SurveillanceSeverity.CRITICAL,
                    suspiciousPackages = pkgs
                )
            }

            if (nonSystemAccessibilityPackages.isNotEmpty()) {
                findings += CallTappingFinding(
                    timestampMs = nowMs,
                    title = "Non-System Accessibility Active During Call",
                    detail = "Third-party Accessibility services active during call: ${nonSystemAccessibilityPackages.joinToString()}",
                    severity = SurveillanceSeverity.CRITICAL,
                    suspiciousPackages = nonSystemAccessibilityPackages
                )
            }
        } else if (nonSystemAccessibilityPackages.isNotEmpty()) {
            findings += CallTappingFinding(
                timestampMs = nowMs,
                title = "Non-System Accessibility Service Enabled",
                detail = "Monitor carefully before placing sensitive calls: ${nonSystemAccessibilityPackages.joinToString()}",
                severity = SurveillanceSeverity.INFO,
                suspiciousPackages = nonSystemAccessibilityPackages
            )
        }

        return findings
    }
}
