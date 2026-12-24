package com.omnimonitor.app.core.diagnostics

import java.net.URI
import kotlin.math.pow

object SensorsAndToolsDepth {
    private val TRACKING_QUERY_PARAMS = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
        "fbclid", "gclid", "igshid", "mc_cid", "mc_eid", "ref_src", "si"
    )

    /**
     * Barometric altitude in meters using standard ICAO barometric formula.
     * Note: requires reference sea-level pressure and is an estimate only.
     */
    fun pressureToAltitudeMeters(pressureHpa: Double, seaLevelPressureHpa: Double = 1013.25): Double {
        if (pressureHpa <= 0.0 || seaLevelPressureHpa <= 0.0) return 0.0
        return 44330.0 * (1.0 - (pressureHpa / seaLevelPressureHpa).pow(0.1903))
    }

    /**
     * Strips known tracking query parameters from a URL string without opening it.
     */
    fun stripTrackingParams(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val query = uri.rawQuery ?: return trimmed
        val kept = query.split("&")
            .filter { pair ->
                val key = pair.substringBefore("=").lowercase()
                key.isNotEmpty() && key !in TRACKING_QUERY_PARAMS && !key.startsWith("utm_")
            }
        val rebuiltQuery = if (kept.isEmpty()) null else kept.joinToString("&")
        return URI(uri.scheme, uri.authority, uri.path, rebuiltQuery, uri.fragment).toString()
    }
}
