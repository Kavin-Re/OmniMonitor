package com.omnimonitor.app.core.intelligence

import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.resilience.EncryptedBackupEngine
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.core.monitoring.HotspotSnapshot
import com.omnimonitor.app.core.timeline.BetweenWindowSummary
import com.omnimonitor.app.telemetry.battery.BatteryAnalyticsSnapshot
import com.omnimonitor.app.telemetry.battery.DrainAttributionResult
import com.omnimonitor.app.telemetry.bluetooth.BleBeaconEntry
import com.omnimonitor.app.telemetry.bluetooth.BluetoothRfSnapshot
import com.omnimonitor.app.telemetry.firewall.FirewallState
import com.omnimonitor.app.telemetry.forensics.DeepSleepSnapshot
import com.omnimonitor.app.telemetry.forensics.ElfAlignmentReport
import com.omnimonitor.app.telemetry.forensics.ExitReasonEntry
import com.omnimonitor.app.telemetry.gnss.GnssSatelliteInfo
import com.omnimonitor.app.telemetry.gnss.GnssSnapshot
import com.omnimonitor.app.telemetry.network.AppNetworkUsage
import com.omnimonitor.app.telemetry.notifications.NotificationEvent
import com.omnimonitor.app.telemetry.storage.DuplicateGroup
import com.omnimonitor.app.telemetry.storage.LargeFileEntry
import com.omnimonitor.app.telemetry.storage.StorageCleanerReport
import com.omnimonitor.app.telemetry.battery.ChargePhase
import com.omnimonitor.app.telemetry.network.BurnRateConfidenceInterval
import com.omnimonitor.app.telemetry.network.NetworkSnapshot
import com.omnimonitor.app.telemetry.radio.LinkAndInterfaceSnapshot
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import com.omnimonitor.app.telemetry.storage.StorageSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class Batch5DepthWorkstationUxTest {

    private val plan = DataPlanSettings(mobileQuotaMb = 1_000L)
    private val mb = 1024L * 1024L

    /** One phone per rule on which that rule applies. */
    private val cases: Map<String, OmniUiState> = mapOf(
        "#114" to OmniUiState(network = NetworkSnapshot(topApps = listOf(AppNetworkUsage("a", "A", 20 * mb, 0, 5 * mb, 15 * mb)))),
        "#115" to OmniUiState(dataPlanSettings = plan, burnRateConfidence = BurnRateConfidenceInterval(250.0, 1.0, 2.0, 3.0)),
        "#116" to OmniUiState(chargePhase = ChargePhase.THERMAL_THROTTLE),
        "#117" to OmniUiState(
            batteryAnalytics = BatteryAnalyticsSnapshot(ratePercentPerHour = -8f), drainAttribution = DrainAttributionResult(emptyMap(), 60.0, "LOW")
        ),
        "#118" to OmniUiState(wakeCoincidencesCount = 10),
        "#119" to OmniUiState(storage = StorageSnapshot(totalBytes = 1_000_000 * mb, freeBytes = 120_000 * mb)),
        "#120" to OmniUiState(storageCleaner = StorageCleanerReport(duplicateGroups = List(5) { DuplicateGroup("$it", 1, emptyList()) })),
        "#121" to OmniUiState(storageCleaner = StorageCleanerReport(largeFiles = List(8) { LargeFileEntry("$it", "/$it", 1) })),
        "#122" to OmniUiState(notifications = List(150) { NotificationEvent(it, "p", "t", "x", 0) }),
        "#123" to OmniUiState(radio = RadioSnapshot(activeTransport = "Wi-Fi", wifiRssiDbm = -88)),
        "#124" to OmniUiState(radio = RadioSnapshot(activeTransport = "Wi-Fi"), linkAndInterfaces = LinkAndInterfaceSnapshot(privateDnsServer = "Off")),
        "#125" to OmniUiState(firewall = FirewallState(isActive = true)),
        "#126" to OmniUiState(timelineSummary = BetweenWindowSummary(0, 0, screenUnlockCount = 80)),
        "#127" to OmniUiState(deepSleep = DeepSleepSnapshot(1, 1, 1, 20f)),
        "#128" to OmniUiState(exitReasons = List(5) { ExitReasonEntry("p", "r", 0, 0, 0) }),
        "#129" to OmniUiState(
            dataPlanSettings = plan, network = NetworkSnapshot(mobileBytes24h = 600 * mb), hotspot = HotspotSnapshot(tetheringBytes24h = 600 * mb)
        ),
        "#130" to OmniUiState(gnss = GnssSnapshot(satellites = listOf(GnssSatelliteInfo(1, "GPS", 20f, 1f, 1f, false)))),
        "#131" to OmniUiState(bluetoothRf = BluetoothRfSnapshot(bleBeacons = List(15) { BleBeaconEntry("$it", "n", -50) })),
        "#132" to OmniUiState(elfReport = ElfAlignmentReport("a.apk", 1, 0, listOf("x.so")))
    )

    @Test
    fun eachRuleFrom114To132AppliesOnlyToItsOwnCase() {
        assertEquals((114..132).map { "#$it" }, cases.keys.toList())
        fun rules(state: OmniUiState) = IntelligenceEngine.evaluate(state).insights.map { it.ruleId }.filter { it in cases }
        assertEquals(emptyList<String>(), rules(OmniUiState()))
        for ((rule, state) in cases) assertEquals(listOf(rule), rules(state))
    }

    @Test
    fun theSummaryStatesTheFinalScore() {
        for (state in cases.values) {
            val report = IntelligenceEngine.evaluate(state)
            val summary = report.insights.single { it.ruleId == "#113" }.detail
            assertTrue(summary, summary.startsWith("Composite Score: ${report.healthScore} / 100"))
        }
        assertTrue(IntelligenceEngine.evaluate(cases.getValue("#127")).healthScore < 100)
    }

    @Test
    fun encryptedBackupEngineV2_roundTripAndStreamingVerify() {
        val fakeSqlite = ("SQLite format 3\u0000" + "payload-data-1234567890").toByteArray(Charsets.UTF_8)
        val pass = "strong-passphrase-99".toCharArray()
        val encrypted = EncryptedBackupEngine.encryptBytes(fakeSqlite, pass)
        assertEquals(2.toByte(), encrypted[4]) // OMBK\x02
        assertTrue(EncryptedBackupEngine.verifyChunked(ByteArrayInputStream(encrypted), pass))
        assertFalse(EncryptedBackupEngine.verifyChunked(ByteArrayInputStream(encrypted), "wrong-pass".toCharArray()))
        val decrypted = EncryptedBackupEngine.decryptBytes(encrypted, pass)
        assertArrayEquals(fakeSqlite, decrypted)
    }

    @Test
    fun webCompanionServer_hostAndOriginValidation() {
        assertTrue(WebCompanionServer.isAllowedHostAndOrigin("127.0.0.1:8765", "http://127.0.0.1:8765", 8765))
        assertTrue(WebCompanionServer.isAllowedHostAndOrigin("localhost:8765", null, 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin("evil.com:8765", null, 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin("127.0.0.1:8765", "https://evil.com", 8765))
    }
}
