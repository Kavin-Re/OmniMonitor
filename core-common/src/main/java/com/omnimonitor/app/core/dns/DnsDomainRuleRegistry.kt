package com.omnimonitor.app.core.dns

object DnsDomainRuleRegistry {
    @Volatile
    var blockGamingDomains: Boolean = false

    @Volatile
    var customDomainMatcher: ((String) -> Boolean)? = null
}
