package com.omnimonitor.app.core.timeline

import com.omnimonitor.app.telemetry.privacy.PrivacyAuditor
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationAndSdkTest {
    @Test
    fun countNotificationsFollowedByUnlock_matchesWithinTwoMinutes() {
        val notifs = listOf(10_000L, 500_000L)
        val unlocks = listOf(45_000L, 900_000L)
        assertEquals(1, TimelineRepository.countNotificationsFollowedByUnlock(notifs, unlocks))
    }

    @Test
    fun detectStaticSdkHints_identifiesDeclaredComponentPrefixes() {
        val hints = PrivacyAuditor.detectStaticSdkHints(
            listOf("com.google.android.gms.ads.AdActivity", "com.example.MainActivity")
        )
        assertEquals(listOf("Google Ads"), hints)
    }
}
