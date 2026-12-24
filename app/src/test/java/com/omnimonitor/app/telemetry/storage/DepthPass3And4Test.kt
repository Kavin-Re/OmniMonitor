package com.omnimonitor.app.telemetry.storage

import com.omnimonitor.app.telemetry.battery.BatteryAndThermalDepth
import com.omnimonitor.app.telemetry.battery.ChargePhase
import com.omnimonitor.app.telemetry.battery.PowerSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DepthPass3And4Test {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    @Test
    fun duplicateFinder_andMagicMismatch_workCorrectly() {
        val f1 = tmp.newFile("a.bin").apply { writeBytes(ByteArray(1024) { 7 }) }
        val f2 = tmp.newFile("b.bin").apply { writeBytes(ByteArray(1024) { 7 }) }
        val f3 = tmp.newFile("c.bin").apply { writeBytes(ByteArray(1024) { 9 }) }
        val dbDir = File(tmp.root, "Databases").apply { mkdirs() }
        val protectedFile = File(dbDir, "db.bin").apply { writeBytes(ByteArray(1024) { 7 }) }

        val dupes = StorageForensicsDepth.findDuplicates(listOf(f1, f2, f3, protectedFile))
        assertEquals(1, dupes.size)
        assertEquals(2, dupes[0].paths.size)

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
        assertNotNull(StorageForensicsDepth.checkMagicMismatch("photo.jpg", pngHeader))
        assertNull(StorageForensicsDepth.checkMagicMismatch("photo.png", pngHeader))
    }

    @Test
    fun batteryIntegration_chargePhase_andUnattributedDrainWork() {
        // 4000mV * 1,000,000uA = 4000mW for 0.5h = 2000 mWh
        val s1 = PowerSample(0L, 4000, 1_000_000L, 50, 320)
        val s2 = PowerSample(1_800_000L, 4000, 1_000_000L, 70, 350)
        assertEquals(2000.0, BatteryAndThermalDepth.integrateEnergyMwh(listOf(s1, s2)), 0.1)
        assertEquals(ChargePhase.THERMAL_THROTTLE, BatteryAndThermalDepth.classifyChargePhase(s2.copy(tempDeciC = 420), true))

        val attr = BatteryAndThermalDepth.attributeDrainWithUnattributed(mapOf("com.game" to 3.0, "com.chat" to 1.0), 20.0)
        assertTrue(attr.unattributedPercent >= 15.0)
        assertEquals(100.0, attr.appSharesPercent.values.sum() + attr.unattributedPercent, 0.01)
    }
}
