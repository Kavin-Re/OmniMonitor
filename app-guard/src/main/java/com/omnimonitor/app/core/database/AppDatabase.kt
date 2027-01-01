package com.omnimonitor.app.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.omnimonitor.app.core.database.dao.GrantDao
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.dao.MeshDao
import com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockGrantEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.database.entity.TotpRecoveryCodeEntity
import com.omnimonitor.app.core.resilience.closeOnceOpen

@Database(
    entities = [
        LockRuleEntity::class,
        LockRuleMemberEntity::class,
        LockPoolUsageEntity::class,
        LockEventEntity::class,
        LockTimerEntity::class,
        LockSuspensionEntity::class,
        PipAppOpJournalEntity::class,
        TotpConfigEntity::class,
        TotpRecoveryCodeEntity::class,
        LockUsageJournalEntity::class,
        DeviceMeshPeerEntity::class,
        MeshOutboxEntity::class,
        LockGrantEntity::class
    ],
    version = 5,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun lockDao(): LockDao
    abstract fun meshDao(): MeshDao
    abstract fun grantDao(): GrantDao

    companion object {
        const val DB_NAME = "omniguard.db"

        /** Adds the grants ledger and a queue with delivery receipts. The old holiday grace and borrowed minutes are moved in by GrantsLedger. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `lock_grants` (`grantId` TEXT NOT NULL, `ruleId` TEXT NOT NULL, " +
                        "`type` TEXT NOT NULL, `minutes` INTEGER NOT NULL, `cycleKey` TEXT, " +
                        "`startsAtUtc` INTEGER NOT NULL, `expiresAtUtc` INTEGER NOT NULL, `source` TEXT NOT NULL, " +
                        "`active` INTEGER NOT NULL, PRIMARY KEY(`grantId`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_lock_grants_ruleId_active` ON `lock_grants` (`ruleId`, `active`)")
                // Nothing ever wrote to the first mesh_outbox, so it can be replaced.
                db.execSQL("DROP TABLE IF EXISTS `mesh_outbox`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `mesh_outbox` (`tokenId` TEXT NOT NULL, `targetPeerId` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, `payload` TEXT NOT NULL, `createdAtUtc` INTEGER NOT NULL, " +
                        "`expiresAtUtc` INTEGER NOT NULL, `status` TEXT NOT NULL, `relayed` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`tokenId`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_mesh_outbox_kind_status` ON `mesh_outbox` (`kind`, `status`)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `lock_pool_usage` ADD COLUMN `saveGraceBudgetMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `lock_pool_usage` SET `saveGraceBudgetMs` = `usedMs` WHERE `saveGraceUsed` = 1")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `lock_rules` ADD COLUMN `weekendOnly` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** A command for several phones has one row for each of them, so the receiver becomes part of the key. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE `mesh_outbox_new` (`tokenId` TEXT NOT NULL, `targetPeerId` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, `payload` TEXT NOT NULL, `createdAtUtc` INTEGER NOT NULL, " +
                        "`expiresAtUtc` INTEGER NOT NULL, `status` TEXT NOT NULL, `relayed` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`tokenId`, `targetPeerId`))"
                )
                db.execSQL(
                    "INSERT INTO `mesh_outbox_new` SELECT `tokenId`, `targetPeerId`, `kind`, `payload`, `createdAtUtc`, " +
                        "`expiresAtUtc`, `status`, `relayed` FROM `mesh_outbox` ORDER BY rowid"
                )
                db.execSQL("DROP TABLE `mesh_outbox`")
                db.execSQL("ALTER TABLE `mesh_outbox_new` RENAME TO `mesh_outbox`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_mesh_outbox_kind_status` ON `mesh_outbox` (`kind`, `status`)")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: build(context, DB_NAME).also { INSTANCE = it }
            }
        }

        internal fun build(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()

        /** Closes the database and runs [block] before anyone can open it again. The next caller gets a new instance. */
        internal fun replaceWhileClosed(block: () -> Unit) = synchronized(this) {
            INSTANCE?.closeOnceOpen()
            INSTANCE = null
            block()
        }
    }
}
