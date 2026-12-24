package com.omnimonitor.app.feature.dossier

import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.telemetry.screentime.ScreenTimeSnapshot
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDossierTest {
    @Test
    fun build_reportsRestrictedWhenUsagePermissionMissing() {
        val state = OmniUiState(screenTime = ScreenTimeSnapshot(hasPermission = false))
        val dossier = AppDossierBuilder.build("com.example.app", state)
        assertTrue(dossier.usage24h is CapabilityResult.Restricted)
    }
}
