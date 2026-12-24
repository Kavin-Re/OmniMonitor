package com.omnimonitor.app.core.diagnostics

data class PrivacyHygieneItem(
    val id: String,
    val title: String,
    val passed: Boolean,
    val recommendation: String
)

data class PrivacyHygieneReport(
    val scorePercent: Int,
    val items: List<PrivacyHygieneItem>
)

object PrivacyHygieneChecklist {
    fun evaluate(
        privateDnsEnabled: Boolean,
        usbDebuggingEnabled: Boolean,
        appLockEnabled: Boolean,
        flagSecureEnabled: Boolean,
        wifiScanningAlwaysAvailable: Boolean
    ): PrivacyHygieneReport {
        val items = listOf(
            PrivacyHygieneItem(
                id = "private_dns",
                title = "Private DNS (DoT)",
                passed = privateDnsEnabled,
                recommendation = "Enable Private DNS in Network Settings to encrypt DNS queries."
            ),
            PrivacyHygieneItem(
                id = "adb_off",
                title = "USB Debugging Disabled",
                passed = !usbDebuggingEnabled,
                recommendation = "Disable USB Debugging when not actively developing."
            ),
            PrivacyHygieneItem(
                id = "app_lock",
                title = "OmniMonitor App Lock",
                passed = appLockEnabled,
                recommendation = "Enable App Lock to protect your device telemetry."
            ),
            PrivacyHygieneItem(
                id = "flag_secure",
                title = "Screenshot Protection (FLAG_SECURE)",
                passed = flagSecureEnabled,
                recommendation = "Enable FLAG_SECURE on sensitive screens."
            ),
            PrivacyHygieneItem(
                id = "wifi_scan",
                title = "Background Wi-Fi Scanning Restricted",
                passed = !wifiScanningAlwaysAvailable,
                recommendation = "Turn off 'Wi-Fi scanning' in Location Services."
            )
        )
        val passedCount = items.count { it.passed }
        val score = (passedCount * 100) / items.size
        return PrivacyHygieneReport(scorePercent = score, items = items)
    }
}
