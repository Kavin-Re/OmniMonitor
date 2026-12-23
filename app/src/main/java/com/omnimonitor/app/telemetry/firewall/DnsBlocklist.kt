package com.omnimonitor.app.telemetry.firewall

object DnsBlocklist {
    private val trackerSuffixes = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "google-analytics.com",
        "app-measurement.com",
        "ads.facebook.com",
        "graph.facebook.com",
        "analytics.tiktok.com",
        "adjust.com",
        "appsflyer.com",
        "mixpanel.com",
        "branch.io",
        "flurry.com",
        "scorecardresearch.com"
    )

    fun isTrackerDomain(domain: String?): Boolean {
        val normalized = domain?.trim()?.lowercase() ?: return false
        if (normalized.isEmpty()) return false
        return trackerSuffixes.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }
}
