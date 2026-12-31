package com.omnimonitor.app.telemetry.gnss

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.util.Locale

data class GnssSatelliteInfo(
    val svid: Int,
    val constellation: String,
    val cn0DbHz: Float,
    val elevationDeg: Float,
    val azimuthDeg: Float,
    val usedInFix: Boolean
)

data class GnssSnapshot(
    val hasLocationPermission: Boolean = false,
    val enabledProviders: List<String> = emptyList(),
    val lastFixSummary: String = "No fix",
    val accuracyMeters: Float? = null,
    val altitudeMeters: Double? = null,
    val speedMps: Float? = null,
    val satellites: List<GnssSatelliteInfo> = emptyList()
)

class GnssTelemetry(private val context: Context) {
    @SuppressLint("MissingPermission")
    fun sample(satellites: List<GnssSatelliteInfo> = emptyList()): GnssSnapshot {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return GnssSnapshot(lastFixSummary = "Location service unavailable")
        val providers = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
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
                speedMps = if (bestLoc.hasSpeed()) bestLoc.speed else null,
                satellites = satellites
            )
        } else {
            GnssSnapshot(
                hasLocationPermission = true,
                enabledProviders = providers,
                lastFixSummary = "No cached fix yet",
                satellites = satellites
            )
        }
    }

    /** The satellites while [watch] is true, and none otherwise. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSatellitesWhile(watch: Flow<Boolean>): Flow<List<GnssSatelliteInfo>> =
        watch.distinctUntilChanged().flatMapLatest { if (it) observeSatellites() else flowOf(emptyList()) }

    @SuppressLint("MissingPermission")
    private fun observeSatellites(): Flow<List<GnssSatelliteInfo>> = callbackFlow {
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val callback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                val list = (0 until status.satelliteCount).map { i ->
                    GnssSatelliteInfo(
                        svid = status.getSvid(i),
                        constellation = constellationLabel(status.getConstellationType(i)),
                        cn0DbHz = status.getCn0DbHz(i),
                        elevationDeg = status.getElevationDegrees(i),
                        azimuthDeg = status.getAzimuthDegrees(i),
                        usedInFix = status.usedInFix(i)
                    )
                }
                trySend(list)
            }
        }
        // The status callback alone does not switch the receiver on: without a request it stays silent on a real phone.
        val keepReceiverOn = object : LocationListener {
            override fun onLocationChanged(location: Location) {}
            override fun onProviderDisabled(provider: String) { trySend(emptyList()) }
            override fun onProviderEnabled(provider: String) {}
        }
        try {
            lm.registerGnssStatusCallback(callback, Handler(Looper.getMainLooper()))
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, keepReceiverOn, Looper.getMainLooper())
        } catch (_: Exception) {
        }
        awaitClose {
            runCatching { lm.removeUpdates(keepReceiverOn) }
            try {
                lm.unregisterGnssStatusCallback(callback)
            } catch (_: Exception) {
            }
        }
    }

    private fun constellationLabel(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
        GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_IRNSS -> "NavIC"
        else -> "Other"
    }
}
