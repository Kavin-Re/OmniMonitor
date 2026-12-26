package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity
import com.omnimonitor.app.core.web.WebCompanionServer
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicesHubTest {

    @Test
    fun webCompanion_buildDevicesJson_containsPeerFields() {
        val peer = DeviceMeshPeerEntity(
            peerId = "pair-abc",
            displayName = "Galaxy A23",
            role = DeviceRole.CHILD_MANAGED.name,
            fingerprint = "deadbeef",
            lastSeenUtc = 1_700_000_000_000L,
            lastSyncedCycleKey = "2026-12-26",
            status = "45m / 90m (OPEN)"
        )
        val json = WebCompanionServer.buildDevicesJson(listOf(peer))
        assertTrue(json.contains("\"count\": 1"))
        assertTrue(json.contains("Galaxy A23"))
        assertTrue(json.contains("45m / 90m (OPEN)"))
    }
}
