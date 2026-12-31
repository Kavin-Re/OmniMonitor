package com.omnimonitor.app.core.resilience

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.room.RoomDatabase
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Encrypted backup and restore of one Room database, shared by all three apps.
 *
 * [open] builds the app's Room database under the given file name, with all its migrations.
 * [replaceWhileClosed] must close the live database, forget the instance, and run the block while nobody can reopen it.
 */
class DatabaseBackup<T : RoomDatabase>(
    context: Context,
    private val databaseName: String,
    private val open: (name: String) -> T,
    private val replaceWhileClosed: (block: () -> Unit) -> Unit
) {
    private val appContext = context.applicationContext
    private val live: File get() = appContext.getDatabasePath(databaseName)
    private val candidateName = "$databaseName.restore"
    private val rollback: File get() = File(live.path + ".rollback")

    class RejectedException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** Writes a complete, consistent copy, including changes that are still in the write-ahead log. */
    @WorkerThread
    fun export(output: OutputStream, passphrase: CharArray) {
        val snapshot = File(appContext.cacheDir, "$databaseName.snapshot")
        try {
            snapshot.delete()
            writeSnapshot(snapshot)
            snapshot.inputStream().use { EncryptedBackupEngine.encryptChunked(it, output, passphrase) }
        } finally {
            snapshot.delete()
        }
    }

    /** Decrypts the whole backup and checks the database inside, without changing anything. */
    @WorkerThread
    fun verify(input: InputStream, passphrase: CharArray) {
        try {
            decryptAndCheck(input, passphrase)
        } finally {
            deleteWithLogs(appContext.getDatabasePath(candidateName))
        }
    }

    /**
     * Replaces the live database. Throws [RejectedException] and leaves the live one as it was when the backup
     * is damaged, encrypted with another passphrase, or from another app. [adjust] can edit the restored copy
     * before it goes live. The caller must restart the process afterwards, see [ProcessRestarter].
     */
    @WorkerThread
    fun restore(input: InputStream, passphrase: CharArray, adjust: (T) -> Unit = {}) {
        val candidate = appContext.getDatabasePath(candidateName)
        try {
            decryptAndCheck(input, passphrase, adjust)
            replaceWhileClosed { swapIn(candidate) }
        } finally {
            deleteWithLogs(candidate)
        }
    }

    private fun writeSnapshot(target: File) {
        SQLiteDatabase.openDatabase(live.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                db.execSQL("VACUUM INTO ?", arrayOf(target.path))
            } else {
                copyWhileLocked(db, target)
            }
        }
    }

    /** Android 10 has SQLite 3.22, which does not know VACUUM INTO. */
    @VisibleForTesting
    internal fun copyWhileLocked(db: SQLiteDatabase, target: File) {
        val log = File(live.path + "-wal")
        repeat(20) {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            db.beginTransactionNonExclusive() // Holds back other writers during the copy.
            try {
                if (log.length() == 0L) {
                    live.copyTo(target, overwrite = true)
                    return
                }
            } finally {
                db.endTransaction()
            }
            Thread.sleep(100)
        }
        error("The database is busy. Try again in a moment.")
    }

    private fun decryptAndCheck(input: InputStream, passphrase: CharArray, adjust: (T) -> Unit = {}) {
        val candidate = appContext.getDatabasePath(candidateName)
        candidate.parentFile?.mkdirs()
        deleteWithLogs(candidate)
        try {
            candidate.outputStream().use { EncryptedBackupEngine.decryptChunked(input, it, passphrase) }
        } catch (e: Exception) {
            throw RejectedException("Wrong passphrase or damaged file.", e)
        }
        val header = candidate.inputStream().use { ins -> ByteArray(16).also { ins.read(it) } }
        if (!EncryptedBackupEngine.hasValidSqliteHeader(header)) throw RejectedException("This is not a database backup.")
        val healthy = runCatching {
            SQLiteDatabase.openDatabase(candidate.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.version > 0 && db.rawQuery("PRAGMA integrity_check", null).use { c ->
                    c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
                }
            }
        }.getOrDefault(false)
        if (!healthy) throw RejectedException("The database in this backup is damaged.")
        // Room itself is the best judge of whether this app can use the file: it migrates it and compares every table.
        val room = open(candidateName)
        try {
            room.openHelper.writableDatabase
            adjust(room)
            room.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        } catch (e: Exception) {
            throw RejectedException("This backup is from another app or a newer version.", e)
        } finally {
            room.close()
        }
        check(File(candidate.path + "-wal").length() == 0L) { "The restored database could not be finished." }
    }

    private fun swapIn(candidate: File) {
        deleteWithLogs(rollback)
        val moved = mutableListOf<Pair<File, File>>()
        try {
            for (suffix in listOf("", "-wal", "-shm")) {
                val from = File(live.path + suffix)
                val to = File(rollback.path + suffix)
                if (!from.exists()) continue
                check(from.renameTo(to)) { "Could not set the current database aside." }
                moved += to to from
            }
            check(candidate.renameTo(live)) { "Could not move the restored database into place." }
        } catch (e: Exception) {
            moved.asReversed().forEach { (from, to) -> from.renameTo(to) }
            throw e
        }
        deleteWithLogs(rollback)
    }

    private fun deleteWithLogs(file: File) {
        for (suffix in listOf("", "-wal", "-shm", "-journal")) File(file.path + suffix).delete()
    }
}

/** Starts the app again in a new process, so that nothing keeps using the database that was replaced. */
object ProcessRestarter {
    fun restart(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        if (launch != null) context.startActivity(Intent.makeRestartActivityTask(launch.component))
        Runtime.getRuntime().exit(0)
    }
}
