package com.omnimonitor.app.core.dns

object DnsDomainRuleRegistry {
    @Volatile
    var blockGamingDomains: Boolean = false

    @Volatile
    var customDomainMatcher: ((String) -> Boolean)? = null

    /** Told about every name that [customDomainMatcher] blocked. Called on the tunnel's thread, so it must be quick. */
    @Volatile
    var onNameBlocked: ((String) -> Unit)? = null
}
