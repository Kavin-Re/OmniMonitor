package com.omnimonitor.app.core.diagnostics

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Vibrator
import android.os.VibratorManager

enum class SelfTestStatus { PASS, UNAVAILABLE, FAIL }

data class HardwareTestResult(
    val id: String,
    val name: String,
    val status: SelfTestStatus,
    val detail: String
)

object HardwareSelfTestSuite {
    fun runProbe(context: Context): List<HardwareTestResult> {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val pm = context.packageManager

        fun sensorTest(id: String, name: String, type: Int): HardwareTestResult {
            val s = sm?.getDefaultSensor(type)
            return if (s != null) {
                HardwareTestResult(id, name, SelfTestStatus.PASS, "${s.vendor} ${s.name} (max=${s.maximumRange})")
            } else {
                HardwareTestResult(id, name, SelfTestStatus.UNAVAILABLE, "Sensor not present on hardware")
            }
        }

        val vibratorOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator?.hasVibrator() == true
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.hasVibrator() == true
        }

        val hasFingerprint = pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)

        return listOf(
            sensorTest("accel", "Accelerometer", Sensor.TYPE_ACCELEROMETER),
            sensorTest("gyro", "Gyroscope", Sensor.TYPE_GYROSCOPE),
            sensorTest("mag", "Magnetometer", Sensor.TYPE_MAGNETIC_FIELD),
            sensorTest("light", "Ambient Light", Sensor.TYPE_LIGHT),
            sensorTest("prox", "Proximity", Sensor.TYPE_PROXIMITY),
            sensorTest("baro", "Barometer", Sensor.TYPE_PRESSURE),
            HardwareTestResult(
                id = "vibrator",
                name = "Haptic / Vibrator",
                status = if (vibratorOk) SelfTestStatus.PASS else SelfTestStatus.UNAVAILABLE,
                detail = if (vibratorOk) "Vibrator hardware ready" else "No vibrator"
            ),
            HardwareTestResult(
                id = "biometric",
                name = "Fingerprint Hardware",
                status = if (hasFingerprint) SelfTestStatus.PASS else SelfTestStatus.UNAVAILABLE,
                detail = if (hasFingerprint) "FEATURE_FINGERPRINT present" else "Not present"
            )
        )
    }

    fun summarizePassRate(results: List<HardwareTestResult>): Int {
        if (results.isEmpty()) return 0
        val passed = results.count { it.status == SelfTestStatus.PASS }
        return (passed * 100) / results.size
    }
}
