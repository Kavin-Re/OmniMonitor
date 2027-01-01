package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A phone that has used version 1 for a while: every table holds rows, and all but the unused queue must survive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GuardMigrationTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun JSONArray?.objects() = if (this == null) emptyList() else List(length()) { getJSONObject(it) }

    private fun tablesOf(version: Int) =
        JSONObject(File("schemas/com.omnimonitor.app.core.database.AppDatabase/$version.json").readText())
            .getJSONObject("database").getJSONArray("entities").objects()

    private val oldTables = tablesOf(1)

    private fun JSONObject.columns() = getJSONArray("fields").objects()

    /** A different value in every column, so a swapped or lost one shows. */
    private fun values(table: JSONObject, row: Int): List<String> = table.columns().mapIndexed { i, column ->
        when {
            row == 2 && !column.optBoolean("notNull") -> "null"
            column.getString("affinity") == "INTEGER" -> "${row * 100 + i}"
            else -> "${column.getString("columnName")}-$row"
        }
    }

    private fun create(version: Int) {
        val file = context.getDatabasePath(AppDatabase.DB_NAME).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (table in tablesOf(version)) {
                val name = table.getString("tableName")
                fun run(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", name))
                run(table.getString("createSql"))
                table.optJSONArray("indices").objects().forEach { run(it.getString("createSql")) }
                for (row in 1..2) {
                    val sql = values(table, row).joinToString(",") { if (it == "null") "NULL" else "'$it'" }
                    db.execSQL("INSERT INTO $name (${table.columns().joinToString(",") { it.getString("columnName") }}) VALUES ($sql)")
                }
            }
            db.version = version
        }
    }

    private val newest = File("schemas/com.omnimonitor.app.core.database.AppDatabase").list()!!.maxOf { it.removeSuffix(".json").toInt() }

    /** Room compares every table with its entity when it opens the file, so a wrong step fails here. */
    @Test
    fun everyVersionOpens_andKeepsItsUsage() = runBlocking {
        for (version in 1 until newest) {
            create(version)
            SQLiteDatabase.openDatabase(context.getDatabasePath(AppDatabase.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE)
                .use { it.execSQL("UPDATE lock_pool_usage SET saveGraceUsed = 1") }
            val dao = AppDatabase.getInstance(context).lockDao()
            val usage = dao.getPoolUsage("ruleId-1", "cycleKey-1", "packageName-1", 103)!!
            val rule = dao.getRule("ruleId-1")!!
            // Whoever had the two minutes to save at least had them for the time used then.
            assertEquals("version $version", if (version < 3) usage.usedMs else 107L, usage.saveGraceBudgetMs)
            if (version < 4) assertEquals(false, rule.weekendOnly)
            AppDatabase.replaceWhileClosed { context.deleteDatabase(AppDatabase.DB_NAME) }
        }
    }

    @Test
    fun everyRowSurvives_andTheNewTablesWork() = runBlocking {
        create(version = 1)
        val db = AppDatabase.getInstance(context)
        val open = db.openHelper.writableDatabase
        assertEquals(newest, open.version)
        for (table in oldTables.filter { it.getString("tableName") != "mesh_outbox" }) {
            val name = table.getString("tableName")
            val columns = table.columns().joinToString(",") { it.getString("columnName") }
            val rows = open.query("SELECT $columns FROM $name ORDER BY rowid").use { cursor ->
                List(cursor.count) {
                    cursor.moveToNext()
                    List(cursor.columnCount) { i -> cursor.getString(i) ?: "null" }
                }
            }
            assertEquals(name, listOf(values(table, 1), values(table, 2)), rows)
        }

        // The real queries read the old rows, and the two new tables accept writes.
        assertEquals("name-1", db.lockDao().getRule("ruleId-1")!!.name)
        val now = 1_800_000_000_000L
        FamilyOutbox.enqueue(context, "OMNI1|x", now)
        assertEquals(listOf("OMNI1|x"), FamilyOutbox.nextFrame(context, now))
        val pool = GameLockoutCoordinator.ensureDefaultGamesPool(context)
        assertTrue(GrantsLedger.borrowFromTomorrow(context, pool, 15, now))
        assertEquals(pool.dailyBudgetMs + 15 * 60_000L, GrantsLedger.allowance(context, pool, now).effectiveBudgetMs)
    }
}
