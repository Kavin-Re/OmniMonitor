package com.omnimonitor.app.core.database.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object DatabaseMigrations {
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `coverage_ledger` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `bootId` TEXT NOT NULL,
                    `collectorName` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `detail` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_coverage_ledger_timestampUtc` ON `coverage_ledger` (`timestampUtc`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `boot_sessions` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `bootId` TEXT NOT NULL,
                    `bootCount` INTEGER NOT NULL,
                    `firstSeenUtc` INTEGER NOT NULL,
                    `bootTimeApproxUtc` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_boot_sessions_bootId` ON `boot_sessions` (`bootId`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `capability_snapshots` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `capabilityName` TEXT NOT NULL,
                    `state` TEXT NOT NULL,
                    `detail` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_capability_snapshots_timestampUtc` ON `capability_snapshots` (`timestampUtc`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `monitoring_sessions` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `sessionType` TEXT NOT NULL,
                    `startTimestampUtc` INTEGER NOT NULL,
                    `endTimestampUtc` INTEGER,
                    `bootId` TEXT NOT NULL,
                    `status` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_monitoring_sessions_startTimestampUtc` ON `monitoring_sessions` (`startTimestampUtc`)")
        }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `intelligence_insights` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `ruleId` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `severity` TEXT NOT NULL,
                    `detail` TEXT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `bootId` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_intelligence_insights_ruleId` ON `intelligence_insights` (`ruleId`)")
        }
    }

    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `collector_coverage` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `collectorName` TEXT NOT NULL,
                    `lastRunUtc` INTEGER NOT NULL,
                    `lastSuccessUtc` INTEGER,
                    `failureCount` INTEGER NOT NULL,
                    `status` TEXT NOT NULL,
                    `lastError` TEXT
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_collector_coverage_collectorName` ON `collector_coverage` (`collectorName`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `charge_sessions` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `startTimestampUtc` INTEGER NOT NULL,
                    `endTimestampUtc` INTEGER,
                    `startPercent` INTEGER NOT NULL,
                    `endPercent` INTEGER,
                    `avgPowerWatts` REAL NOT NULL,
                    `chargerQuality` TEXT NOT NULL,
                    `bootId` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_charge_sessions_startTimestampUtc` ON `charge_sessions` (`startTimestampUtc`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `timeline_notes` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `noteText` TEXT NOT NULL,
                    `tag` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_timeline_notes_timestampUtc` ON `timeline_notes` (`timestampUtc`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `signal_deadzones` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `transport` TEXT NOT NULL,
                    `rssiDbm` INTEGER NOT NULL,
                    `detail` TEXT NOT NULL,
                    `bootId` TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_signal_deadzones_timestampUtc` ON `signal_deadzones` (`timestampUtc`)")
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
}
