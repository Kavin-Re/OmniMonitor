package com.omnimonitor.sentinel

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaRecorder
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
    val suspiciousPackages: List<String>,
    /** False when something is recording but Android hides which app it is. */
    val attributed: Boolean = true
)

data class ActiveAudioCaptureInfo(
    val audioSource: Int,
    val packageName: String?,
    val isSilenced: Boolean = false
)

data class CallContext(val isActive: Boolean, val callPackages: Set<String> = emptySet())

data class CallScanResult(val call: CallContext, val findings: List<CallTappingFinding>)

/** Looks for a second app that records while a phone or internet call is running. */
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
    private val PHONE_PACKAGES = setOf("com.android.phone", "com.android.server.telecom", "com.android.incallui", "com.samsung.android.incallui")
    private const val GUARD_PACKAGE_PREFIX = "com.omniguard."

    fun scan(context: Context): CallScanResult {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

        val hasPhonePerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        @Suppress("DEPRECATION")
        val offHook = hasPhonePerm && runCatching { tm?.callState }.getOrNull() == TelephonyManager.CALL_STATE_OFFHOOK
        val isVoip = am?.mode == AudioManager.MODE_IN_COMMUNICATION

        val recordings = runCatching { am?.activeRecordingConfigurations }.getOrNull().orEmpty()
        val attribution = if (recordings.isNotEmpty() && ShizukuShellExecutor.isShizukuAvailable()) {
            ShizukuAttributionSnapshot(
                audioClients = SensorAttribution.parseRecordingClients(ShizukuShellExecutor.run(SensorAttribution.AUDIO_COMMAND).second)
            )
        } else ShizukuAttributionSnapshot()

        return evaluate(
            isCallActive = offHook || isVoip || am?.mode == AudioManager.MODE_IN_CALL,
            isVoip = isVoip,
            defaultDialerPackage = runCatching { telecom?.defaultDialerPackage }.getOrNull(),
            activeCaptures = recordings.map {
                ActiveAudioCaptureInfo(it.clientAudioSource, attribution.micPackage(it.clientAudioSessionId), it.isClientSilenced)
            },
            nonSystemAccessibilityPackages = thirdPartyAccessibility(context)
        )
    }

    private fun thirdPartyAccessibility(context: Context): List<String> = runCatching {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        manager?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
            .mapNotNull { it.resolveInfo?.serviceInfo?.applicationInfo }
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { it.packageName }
            .distinct()
            .filterNot { isOurGuard(context, it) }
    }.getOrDefault(emptyList())

    /** The name alone proves nothing, so the app must also be signed with our key. */
    private fun isOurGuard(context: Context, pkg: String): Boolean = pkg.startsWith(GUARD_PACKAGE_PREFIX) &&
        context.packageManager.checkSignatures(context.packageName, pkg) == PackageManager.SIGNATURE_MATCH

    fun evaluate(
        isCallActive: Boolean,
        isVoip: Boolean,
        defaultDialerPackage: String?,
        activeCaptures: List<ActiveAudioCaptureInfo>,
        nonSystemAccessibilityPackages: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): CallScanResult {
        val audible = activeCaptures.filter { !it.isSilenced && it.audioSource in SENSITIVE_CALL_SOURCES }
        // Android lets one app own the call microphone. A second one that asks for it is not the call app.
        val callCapture = if (isVoip) audible.firstOrNull { it.audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION } else null
        val callPackages = PHONE_PACKAGES + setOfNotNull(defaultDialerPackage, callCapture?.packageName)
        val findings = mutableListOf<CallTappingFinding>()

        if (isCallActive) {
            val others = audible.filter { it !== callCapture && it.packageName !in callPackages }
            val (named, hidden) = others.partition { it.packageName != null }
            fun sources(captures: List<ActiveAudioCaptureInfo>) = captures.joinToString { SensorSurveillanceMonitor.audioSourceLabel(it.audioSource) }
            if (named.isNotEmpty()) {
                val packages = named.mapNotNull { it.packageName }.distinct()
                val withAccess = packages.filter { it in nonSystemAccessibilityPackages }
                findings += CallTappingFinding(
                    timestampMs = nowMs,
                    title = "Another app is recording during your call",
                    detail = "${packages.joinToString()} is recording (${sources(named)}) during a call." +
                        if (withAccess.isEmpty()) "" else " It can also read the screen through Accessibility.",
                    severity = SurveillanceSeverity.CRITICAL,
                    suspiciousPackages = packages
                )
            }
            if (hidden.isNotEmpty()) {
                findings += CallTappingFinding(
                    timestampMs = nowMs,
                    title = "Microphone in use during a call",
                    detail = "${hidden.size} recording(s) (${sources(hidden)}). Android hides the app's name, so this may be the call itself.",
                    severity = SurveillanceSeverity.INFO,
                    suspiciousPackages = emptyList(),
                    attributed = false
                )
            }
        }
        if (nonSystemAccessibilityPackages.isNotEmpty()) {
            findings += CallTappingFinding(
                timestampMs = nowMs,
                title = "Accessibility service from another app is on",
                detail = "These apps can read the screen, also during calls: ${nonSystemAccessibilityPackages.joinToString()}",
                severity = SurveillanceSeverity.INFO,
                suspiciousPackages = nonSystemAccessibilityPackages
            )
        }
        return CallScanResult(CallContext(isCallActive, if (isCallActive) callPackages else emptySet()), findings)
    }
}
