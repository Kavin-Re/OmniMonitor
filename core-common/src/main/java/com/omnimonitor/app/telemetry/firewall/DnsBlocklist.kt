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

    /** Browsers use these to look names up over HTTPS, around any DNS filter. Without them they use the system's DNS. */
    private val encryptedDnsHosts = listOf(
        "use-application-dns.net",
        "dns.google",
        "cloudflare-dns.com",
        "one.one.one.one",
        "dns.quad9.net",
        "doh.opendns.com",
        "dns.nextdns.io",
        "dns.adguard-dns.com",
        "doh.cleanbrowsing.org"
    )

    fun isEncryptedDnsHost(domain: String): Boolean {
        val normalized = domain.trim().lowercase()
        return encryptedDnsHosts.any { normalized == it || normalized.endsWith(".$it") }
    }

    fun isTrackerDomain(domain: String?): Boolean {
        val normalized = domain?.trim()?.lowercase() ?: return false
        if (normalized.isEmpty()) return false
        return trackerSuffixes.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }
}
