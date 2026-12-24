package com.omnimonitor.app.core.diagnostics

import com.omnimonitor.app.feature.lockout.ShellCommandExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SprintC2Test {
    @Test
    fun deviceSnapshotDiff_detectsAddedRemovedAndUpgradedPackages() {
        val oldSnap = DeviceSnapshot(
            name = "Baseline",
            timestampUtc = 1000L,
            batteryPercent = 80,
            freeStorageMb = 10_000L,
            packages = listOf(
                PackageSnapshotEntry("com.app.a", 1L, "1.0", false),
                PackageSnapshotEntry("com.app.b", 1L, "1.0", false)
            )
        )
        val newSnap = DeviceSnapshot(
            name = "After",
            timestampUtc = 2000L,
            batteryPercent = 72,
            freeStorageMb = 9_500L,
            packages = listOf(
                PackageSnapshotEntry("com.app.a", 2L, "2.0", false),
                PackageSnapshotEntry("com.app.c", 1L, "1.0", false)
            )
        )
        val diff = DeviceSnapshotEngine.diff(oldSnap, newSnap)
        assertEquals(1, diff.addedPackages.size)
        assertEquals("com.app.c", diff.addedPackages[0].packageName)
        assertEquals(1, diff.removedPackages.size)
        assertEquals("com.app.b", diff.removedPackages[0].packageName)
        assertEquals(1, diff.upgradedPackages.size)
        assertEquals(-8, diff.batteryDelta)
        assertEquals(-500L, diff.freeStorageDeltaMb)
    }

    @Test
    fun freezePackageSafely_refusesProtectedPackages() {
        var executed = false
        val exec = ShellCommandExecutor { _ -> executed = true; 0 to "ok" }
        assertFalse(ApkExportAndFreeze.freezePackageSafely("com.android.systemui", emptySet(), 0, exec))
        assertFalse(executed)

        assertTrue(ApkExportAndFreeze.freezePackageSafely("com.example.bloat", emptySet(), 0, exec))
        assertTrue(executed)
    }

    @Test
    fun privacyHygieneChecklist_computesAccurateScore() {
        val report = PrivacyHygieneChecklist.evaluate(
            privateDnsEnabled = true,
            usbDebuggingEnabled = false,
            appLockEnabled = true,
            flagSecureEnabled = false,
            wifiScanningAlwaysAvailable = true
        )
        assertEquals(60, report.scorePercent)
    }
}
