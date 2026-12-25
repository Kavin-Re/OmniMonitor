package com.omnimonitor.app.telemetry.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class SensorReading(
    val type: Int,
    val name: String,
    val vendor: String,
    val powerMa: Float,
    val formattedValues: String
)

data class SensorUtilitiesSnapshot(
    val readings: List<SensorReading> = emptyList(),
    val totalDiscoveredSensors: Int = 0,
    val compassDegrees: Int? = null,
    val compassCardinal: String = "—",
    val levelPitchDeg: Int? = null,
    val levelRollDeg: Int? = null,
    val ambientLux: Float? = null,
    val pressureHpa: Float? = null,
    val estimatedAltitudeMeters: Float? = null
)

class SensorTelemetry(private val context: Context) {
    fun observeSensors(): Flow<List<SensorReading>> = callbackFlow {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (sm == null) {
            trySend(emptyList())
            awaitClose { }
            return@callbackFlow
        }
        val targetTypes = listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_PROXIMITY,
            Sensor.TYPE_AMBIENT_TEMPERATURE
        )

        val latest = linkedMapOf<Int, SensorReading>()
        val sensors = targetTypes.mapNotNull { sm.getDefaultSensor(it) }

        val initialSnapshot = synchronized(latest) {
            sensors.forEach { sensor ->
                latest[sensor.type] = SensorReading(
                    type = sensor.type,
                    name = sensor.name,
                    vendor = sensor.vendor,
                    powerMa = sensor.power,
                    formattedValues = "Waiting..."
                )
            }
            latest.values.toList()
        }
        trySend(initialSnapshot)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val formatted = event.values.take(3).joinToString(", ") {
                    String.format(Locale.US, "%.2f", it)
                }
                val snapshot = synchronized(latest) {
                    latest[event.sensor.type] = SensorReading(
                        type = event.sensor.type,
                        name = event.sensor.name,
                        vendor = event.sensor.vendor,
                        powerMa = event.sensor.power,
                        formattedValues = formatted
                    )
                    latest.values.toList()
                }
                trySend(snapshot)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        sensors.forEach { sensor ->
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        }

        awaitClose {
            sm.unregisterListener(listener)
        }
    }

    companion object {
        fun computeUtilities(readings: List<SensorReading>, totalCount: Int): SensorUtilitiesSnapshot {
            val accel = readings.firstOrNull { it.type == Sensor.TYPE_ACCELEROMETER }
                ?.formattedValues?.split(", ")?.mapNotNull { it.toFloatOrNull() }
            val mag = readings.firstOrNull { it.type == Sensor.TYPE_MAGNETIC_FIELD }
                ?.formattedValues?.split(", ")?.mapNotNull { it.toFloatOrNull() }
            val lux = readings.firstOrNull { it.type == Sensor.TYPE_LIGHT }
                ?.formattedValues?.split(", ")?.firstOrNull()?.toFloatOrNull()
            val pressure = readings.firstOrNull { it.type == Sensor.TYPE_PRESSURE }
                ?.formattedValues?.split(", ")?.firstOrNull()?.toFloatOrNull()
                ?.takeIf { it.isFinite() && it > 0f }
            val altitude = pressure?.let {
                SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, it)
                    .takeIf { alt -> alt.isFinite() }
            }

            var pitchDeg: Int? = null
            var rollDeg: Int? = null
            if (accel != null && accel.size >= 3) {
                val ax = accel[0]
                val ay = accel[1]
                val az = accel[2]
                pitchDeg = Math.toDegrees(atan2(ax.toDouble(), sqrt((ay * ay + az * az).toDouble()))).roundToInt()
                rollDeg = Math.toDegrees(atan2(ay.toDouble(), sqrt((ax * ax + az * az).toDouble()))).roundToInt()
            }

            var compassDeg: Int? = null
            var cardinal = "—"
            if (accel != null && accel.size >= 3 && mag != null && mag.size >= 3) {
                val r = FloatArray(9)
                val i = FloatArray(9)
                if (SensorManager.getRotationMatrix(r, i, accel.take(3).toFloatArray(), mag.take(3).toFloatArray())) {
                    val orientation = FloatArray(3)
                    SensorManager.getOrientation(r, orientation)
                    val deg = ((Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0).roundToInt()
                    compassDeg = deg
                    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
                    cardinal = dirs[((deg + 22) / 45) % 8]
                }
            }

            return SensorUtilitiesSnapshot(
                readings = readings,
                totalDiscoveredSensors = totalCount,
                compassDegrees = compassDeg,
                compassCardinal = cardinal,
                levelPitchDeg = pitchDeg,
                levelRollDeg = rollDeg,
                ambientLux = lux,
                pressureHpa = pressure,
                estimatedAltitudeMeters = altitude
            )
        }
    }
}
