package com.omnimonitor.app.core.history

import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.export.TelemetryExporter
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object HistoryExporter {
    /** One CSV file per table, read row by row so that a large history fits in memory. */
    fun writeZip(db: AppDatabase, output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            for (table in HistoryKeeper.EXPORTED_TABLES) {
                zip.putNextEntry(ZipEntry("$table.csv"))
                val writer = zip.bufferedWriter()
                db.openHelper.readableDatabase.query("SELECT * FROM $table").use { rows ->
                    writer.appendLine(rows.columnNames.joinToString(","))
                    while (rows.moveToNext()) {
                        writer.appendLine(
                            (0 until rows.columnCount).joinToString(",") { i ->
                                when (rows.getType(i)) {
                                    android.database.Cursor.FIELD_TYPE_NULL -> ""
                                    android.database.Cursor.FIELD_TYPE_STRING -> TelemetryExporter.neutralizeCsvCell(rows.getString(i))
                                    else -> rows.getString(i)
                                }
                            }
                        )
                    }
                }
                writer.flush()
                zip.closeEntry()
            }
        }
    }
}
