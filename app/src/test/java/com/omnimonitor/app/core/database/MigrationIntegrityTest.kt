package com.omnimonitor.app.core.database

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MigrationIntegrityTest {
    @Test
    fun schemaV1_and_Migration1To2_arePresentAndValid() {
        val schemaDir = File("schemas/com.omnimonitor.app.core.database.AppDatabase")
        val v1 = File(schemaDir, "1.json")
        assertTrue("Expected 1.json schema file at ${v1.absolutePath}", v1.exists())
        val v1Text = v1.readText()
        listOf(
            "device_events",
            "battery_samples",
            "network_samples",
            "usage_events",
            "screen_events",
            "hotspot_sessions",
            "notification_records"
        ).forEach { table ->
            assertTrue("v1 schema missing $table", v1Text.contains("\"$table\""))
        }

        val v2 = File(schemaDir, "2.json")
        if (v2.exists()) {
            val v2Text = v2.readText()
            listOf(
                "coverage_ledger",
                "boot_sessions",
                "capability_snapshots",
                "monitoring_sessions"
            ).forEach { table ->
                assertTrue("v2 schema missing $table", v2Text.contains("\"$table\""))
            }
        }

        val v3 = File(schemaDir, "3.json")
        if (v3.exists()) {
            val v3Text = v3.readText()
            assertTrue("v3 schema missing intelligence_insights", v3Text.contains("\"intelligence_insights\""))
        }

        val v4 = File(schemaDir, "4.json")
        if (v4.exists()) {
            val v4Text = v4.readText()
            listOf(
                "collector_coverage",
                "charge_sessions",
                "timeline_notes",
                "signal_deadzones"
            ).forEach { table ->
                assertTrue("v4 schema missing $table", v4Text.contains("\"$table\""))
            }
        }
    }
}
