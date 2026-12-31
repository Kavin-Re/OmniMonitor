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

    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_rules` (
                    `ruleId` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `isPoolRule` INTEGER NOT NULL,
                    `dailyBudgetMs` INTEGER NOT NULL,
                    `maxSessionMs` INTEGER NOT NULL,
                    `cooldownMinutes` INTEGER NOT NULL,
                    `gapForgivenessMs` INTEGER NOT NULL,
                    `zoneId` TEXT NOT NULL,
                    `resetHour` INTEGER NOT NULL,
                    `rolloverEnabled` INTEGER NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `strictMode` INTEGER NOT NULL,
                    `updatedAtUtc` INTEGER NOT NULL,
                    PRIMARY KEY(`ruleId`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_rules_enabled` ON `lock_rules` (`enabled`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_rule_members` (
                    `ruleId` TEXT NOT NULL,
                    `packageName` TEXT NOT NULL,
                    `userSerial` INTEGER NOT NULL,
                    `signerSha256` TEXT,
                    `source` TEXT NOT NULL,
                    `excluded` INTEGER NOT NULL,
                    PRIMARY KEY(`ruleId`, `packageName`, `userSerial`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_rule_members_packageName_userSerial` ON `lock_rule_members` (`packageName`, `userSerial`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_pool_usage` (
                    `ruleId` TEXT NOT NULL,
                    `cycleKey` TEXT NOT NULL,
                    `packageName` TEXT NOT NULL,
                    `userSerial` INTEGER NOT NULL,
                    `usedMs` INTEGER NOT NULL,
                    `saveGraceUsed` INTEGER NOT NULL,
                    `lastUpdatedUtc` INTEGER NOT NULL,
                    PRIMARY KEY(`ruleId`, `cycleKey`, `packageName`, `userSerial`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_pool_usage_cycleKey` ON `lock_pool_usage` (`cycleKey`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_usage_journal` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `ruleId` TEXT NOT NULL,
                    `cycleKey` TEXT NOT NULL,
                    `packageName` TEXT NOT NULL,
                    `userSerial` INTEGER NOT NULL,
                    `bootId` TEXT NOT NULL,
                    `startElapsedMs` INTEGER NOT NULL,
                    `endElapsedMs` INTEGER NOT NULL,
                    `deltaMs` INTEGER NOT NULL,
                    `source` TEXT NOT NULL,
                    `recordedAtUtc` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_usage_journal_ruleId_cycleKey` ON `lock_usage_journal` (`ruleId`, `cycleKey`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_usage_journal_packageName_userSerial` ON `lock_usage_journal` (`packageName`, `userSerial`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_events` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `elapsedRealtimeMs` INTEGER NOT NULL,
                    `bootId` TEXT NOT NULL,
                    `ruleId` TEXT,
                    `packageName` TEXT,
                    `userSerial` INTEGER,
                    `eventType` TEXT NOT NULL,
                    `detail` TEXT NOT NULL,
                    `metadataJson` TEXT
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_events_timestampUtc` ON `lock_events` (`timestampUtc`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_events_ruleId_timestampUtc` ON `lock_events` (`ruleId`, `timestampUtc`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_events_eventType` ON `lock_events` (`eventType`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_timers` (
                    `timerKey` TEXT NOT NULL,
                    `ruleId` TEXT NOT NULL,
                    `packageName` TEXT NOT NULL,
                    `userSerial` INTEGER NOT NULL,
                    `timerType` TEXT NOT NULL,
                    `startedAtUtc` INTEGER NOT NULL,
                    `expiresAtUtc` INTEGER NOT NULL,
                    `lastActiveElapsedMs` INTEGER NOT NULL,
                    `bootId` TEXT NOT NULL,
                    `active` INTEGER NOT NULL,
                    PRIMARY KEY(`timerKey`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_timers_ruleId_active` ON `lock_timers` (`ruleId`, `active`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `lock_suspensions` (
                    `packageName` TEXT NOT NULL,
                    `userSerial` INTEGER NOT NULL,
                    `ruleId` TEXT NOT NULL,
                    `suspendedAtUtc` INTEGER NOT NULL,
                    `priorFlagSuspended` INTEGER NOT NULL,
                    `restoredAtUtc` INTEGER,
                    `status` TEXT NOT NULL,
                    PRIMARY KEY(`packageName`, `userSerial`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_suspensions_status` ON `lock_suspensions` (`status`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `pip_appop_journal` (
                    `packageName` TEXT NOT NULL,
                    `uid` INTEGER NOT NULL,
                    `priorMode` INTEGER NOT NULL,
                    `changedAtUtc` INTEGER NOT NULL,
                    `restoredAtUtc` INTEGER,
                    `active` INTEGER NOT NULL,
                    PRIMARY KEY(`packageName`, `uid`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_pip_appop_journal_active` ON `pip_appop_journal` (`active`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `totp_config` (
                    `id` INTEGER NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `partnerMode` INTEGER NOT NULL,
                    `algorithm` TEXT NOT NULL,
                    `digits` INTEGER NOT NULL,
                    `periodSeconds` INTEGER NOT NULL,
                    `keystoreAlias` TEXT NOT NULL,
                    `encryptedSecretBase64` TEXT NOT NULL,
                    `ivBase64` TEXT NOT NULL,
                    `lastAcceptedStep` INTEGER NOT NULL,
                    `failedAttempts` INTEGER NOT NULL,
                    `lockoutUntilUtc` INTEGER NOT NULL,
                    `updatedAtUtc` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `totp_recovery_codes` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `codeHashHex` TEXT NOT NULL,
                    `saltHex` TEXT NOT NULL,
                    `used` INTEGER NOT NULL,
                    `usedAtUtc` INTEGER,
                    `createdAtUtc` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_totp_recovery_codes_used` ON `totp_recovery_codes` (`used`)")
        }
    }

    val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_timers_active` ON `lock_timers` (`active`)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `device_mesh_peers` (
                    `peerId` TEXT NOT NULL,
                    `displayName` TEXT NOT NULL,
                    `role` TEXT NOT NULL,
                    `fingerprint` TEXT NOT NULL,
                    `lastSeenUtc` INTEGER NOT NULL,
                    `lastSyncedCycleKey` TEXT,
                    `status` TEXT NOT NULL,
                    PRIMARY KEY(`peerId`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_device_mesh_peers_lastSeenUtc` ON `device_mesh_peers` (`lastSeenUtc`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `mesh_outbox` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `targetPeerId` TEXT NOT NULL,
                    `payload` TEXT NOT NULL,
                    `createdAtUtc` INTEGER NOT NULL,
                    `attempts` INTEGER NOT NULL,
                    `sent` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_mesh_outbox_sent_createdAtUtc` ON `mesh_outbox` (`sent`, `createdAtUtc`)")
        }
    }

    /** Hourly and daily figures, "not measured" traffic, and no more tables of the lock feature that moved to OmniGuard. */
    val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `metric_rollups` (
                    `metric` TEXT NOT NULL,
                    `bucketMs` INTEGER NOT NULL,
                    `bucketStartUtc` INTEGER NOT NULL,
                    `samples` INTEGER NOT NULL,
                    `minValue` REAL NOT NULL,
                    `maxValue` REAL NOT NULL,
                    `avgValue` REAL NOT NULL,
                    PRIMARY KEY(`metric`, `bucketMs`, `bucketStartUtc`)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `network_samples_new` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `timestampUtc` INTEGER NOT NULL,
                    `elapsedRealtimeMs` INTEGER NOT NULL,
                    `bootId` TEXT NOT NULL,
                    `rxBytesPerSec` INTEGER NOT NULL,
                    `txBytesPerSec` INTEGER NOT NULL,
                    `wifiBytes24h` INTEGER,
                    `mobileBytes24h` INTEGER,
                    `tetheringBytes24h` INTEGER,
                    `activeTransport` TEXT NOT NULL
                )
                """.trimIndent()
            )
            // The live service used to write 0 for both when it had not measured them.
            db.execSQL(
                """
                INSERT INTO `network_samples_new`
                SELECT `id`, `timestampUtc`, `elapsedRealtimeMs`, `bootId`, `rxBytesPerSec`, `txBytesPerSec`,
                    CASE WHEN `wifiBytes24h` = 0 AND `mobileBytes24h` = 0 THEN NULL ELSE `wifiBytes24h` END,
                    CASE WHEN `wifiBytes24h` = 0 AND `mobileBytes24h` = 0 THEN NULL ELSE `mobileBytes24h` END,
                    `tetheringBytes24h`, `activeTransport`
                FROM `network_samples`
                """.trimIndent()
            )
            db.execSQL("DROP TABLE `network_samples`")
            db.execSQL("ALTER TABLE `network_samples_new` RENAME TO `network_samples`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_network_samples_timestampUtc` ON `network_samples` (`timestampUtc`)")
            for (table in LOCK_TABLES) db.execSQL("DROP TABLE IF EXISTS `$table`")
        }
    }

    private val LOCK_TABLES = listOf(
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
    )

    val ALL: Array<Migration> = arrayOf(
        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7
    )
}
