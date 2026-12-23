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

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3)
}
