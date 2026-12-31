package com.omnimonitor.app.core.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.migrations.DatabaseMigrations
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Builds every old version of the database from its recorded schema and migrates it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MigrationIntegrityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val latest = DatabaseMigrations.ALL.maxOf { it.endVersion }

    @After
    fun tearDown() {
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.let {
            (it.get(null) as AppDatabase?)?.close()
            it.set(null, null)
        }
    }

    private fun schema(version: Int): JSONObject {
        val file = File("schemas/com.omnimonitor.app.core.database.AppDatabase/$version.json")
        assertTrue("The schema of version $version is missing", file.exists())
        return JSONObject(file.readText()).getJSONObject("database")
    }

    private fun create(name: String?, version: Int): SupportSQLiteOpenHelper {
        val callback = object : SupportSQLiteOpenHelper.Callback(version) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                val schema = schema(version)
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    fun run(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", entity.getString("tableName")))
                    run(entity.getString("createSql"))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (k in 0 until indices.length()) run(indices.getJSONObject(k).getString("createSql"))
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("not used")
        }
        return FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration(context, name, callback))
    }

    /** Tables with their columns, and indices, in an order that does not depend on how they were made. */
    private fun structure(db: SupportSQLiteDatabase): List<String> {
        fun rows(sql: String): List<List<String?>> = db.query(sql).use { c ->
            buildList { while (c.moveToNext()) add((0 until c.columnCount).map { c.getString(it) }) }
        }
        val names = rows("SELECT type, name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata', 'room_master_table')")
        return names.flatMap { (type, name) ->
            // The position of a column does not matter to Room.
            val parts = if (type == "table") rows("PRAGMA table_info(`$name`)").map { it.drop(1) } else rows("PRAGMA index_xinfo(`$name`)").map { it.drop(2) }
            parts.map { "$type $name $it" }
        }.sorted()
    }

    @Test
    fun everyMigrationGivesExactlyTheNextSchema() {
        assertEquals((1 until latest).toList(), DatabaseMigrations.ALL.map { it.startVersion }.sorted())
        for (migration in DatabaseMigrations.ALL) {
            val old = create(null, migration.startVersion)
            val fresh = create(null, migration.endVersion)
            migration.migrate(old.writableDatabase)
            assertEquals(
                "${migration.startVersion} to ${migration.endVersion}",
                structure(fresh.writableDatabase), structure(old.writableDatabase)
            )
            old.close()
            fresh.close()
        }
    }

    @Test
    fun historySurvivesTheUpgradeFromEveryVersion() = runBlocking {
        val name = "omnimonitor.db".let { default -> databaseName() ?: default }
        for (version in 1 until latest) {
            context.deleteDatabase(name)
            create(name, version).apply {
                writableDatabase.execSQL(
                    "INSERT INTO hotspot_sessions (startTimestampUtc, startElapsedMs, bootId, detectionSource, confidence, stateLabel) VALUES (5, 5, 'boot', 'test', 1.0, 'v$version')"
                )
                close()
            }
            val db = AppDatabase.getInstance(context)
            // Opening it makes Room compare the whole schema.
            assertEquals("v$version", db.sampleDao().openHotspotSession("boot")?.stateLabel)
            tearDown()
        }
    }

    private fun databaseName(): String? {
        AppDatabase.getInstance(context).openHelper.writableDatabase
        return AppDatabase.getInstance(context).openHelper.databaseName.also { tearDown() }
    }
}
