package com.omnimonitor.app.telemetry.gnss

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import java.util.Locale

data class GnssSnapshot(
    val hasLocationPermission: Boolean = false,
    val enabledProviders: List<String> = emptyList(),
    val lastFixSummary: String = "No fix",
    val accuracyMeters: Float? = null,
    val altitudeMeters: Double? = null,
    val speedMps: Float? = null
)

class GnssTelemetry(private val context: Context) {
    @SuppressLint("MissingPermission")
    fun sample(): GnssSnapshot {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPerm) {
            return GnssSnapshot(
                hasLocationPermission = false,
                enabledProviders = providers,
                lastFixSummary = "Grant Location permission to read fix"
            )
        }

        val bestLoc = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { provider ->
                try {
                    lm.getLastKnownLocation(provider)
                } catch (_: Exception) {
                    null
                }
            }
            .maxByOrNull { it.time }

        return if (bestLoc != null) {
            GnssSnapshot(
                hasLocationPermission = true,
                enabledProviders = providers,
                lastFixSummary = String.format(
                    Locale.US,
                    "%.5f, %.5f (%s)",
                    bestLoc.latitude,
                    bestLoc.longitude,
                    bestLoc.provider ?: "?"
                ),
                accuracyMeters = if (bestLoc.hasAccuracy()) bestLoc.accuracy else null,
                altitudeMeters = if (bestLoc.hasAltitude()) bestLoc.altitude else null,
                speedMps = if (bestLoc.hasSpeed()) bestLoc.speed else null
            )
        } else {
            GnssSnapshot(
                hasLocationPermission = true,
                enabledProviders = providers,
                lastFixSummary = "No cached fix yet"
            )
        }
    }
}
