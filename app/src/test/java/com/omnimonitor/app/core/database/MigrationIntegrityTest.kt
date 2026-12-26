package com.omnimonitor.app.core.database

import com.omnimonitor.app.core.database.migrations.DatabaseMigrations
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

        val v5 = File(schemaDir, "5.json")
        if (v5.exists()) {
            val v5Text = v5.readText()
            listOf(
                "lock_rules",
                "lock_rule_members",
                "lock_pool_usage",
                "lock_usage_journal",
                "lock_events",
                "lock_timers",
                "lock_suspensions",
                "pip_appop_journal",
                "totp_config",
                "totp_recovery_codes"
            ).forEach { table ->
                assertTrue("v5 schema missing $table", v5Text.contains("\"$table\""))
            }
            assertTrue("v5 schema must not contain SQL CHECK constraints", !v5Text.contains("CHECK("))
        }

        val v6 = File(schemaDir, "6.json")
        if (v6.exists()) {
            val v6Text = v6.readText()
            assertTrue("v6 schema missing device_mesh_peers", v6Text.contains("\"device_mesh_peers\""))
            assertTrue("v6 schema missing mesh_outbox", v6Text.contains("\"mesh_outbox\""))
        }
    }

    @Test
    fun databaseMigrations_coverVersions1Through6_sequentially() {
        val all = DatabaseMigrations.ALL
        assertTrue("Expected at least 5 migrations (1->2..5->6)", all.size >= 5)
        for (v in 1..5) {
            val found = all.any { it.startVersion == v && it.endVersion == v + 1 }
            assertTrue("Missing migration ${v} -> ${v + 1}", found)
        }
    }
}
