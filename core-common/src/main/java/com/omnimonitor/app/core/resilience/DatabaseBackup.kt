package com.omnimonitor.app.core.resilience

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.room.RoomDatabase
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer

/**
 * Closes a database that another thread may be opening for the first time. Room takes its two locks in one order to open
 * and in the other to close, so the two can wait for each other for good. Opening it first makes this thread wait its turn.
 */
fun RoomDatabase.closeOnceOpen() {
    runCatching { openHelper.writableDatabase }
    close()
}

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

    /**
     * Writes a complete, consistent copy, including changes that are still in the write-ahead log. [settings] is
     * whatever the app keeps outside the database. Without it the file has the first format, which older versions read.
     */
    @WorkerThread
    fun export(output: OutputStream, passphrase: CharArray, settings: ByteArray? = null) {
        val snapshot = File(appContext.cacheDir, "$databaseName.snapshot")
        try {
            snapshot.delete()
            writeSnapshot(snapshot)
            snapshot.inputStream().use { database ->
                val content = if (settings == null) database else SequenceInputStream(envelopeStart(settings).inputStream(), database)
                EncryptedBackupEngine.encryptChunked(content, output, passphrase)
            }
        } finally {
            snapshot.delete()
        }
    }

    /** Decrypts the whole backup and checks the database inside, without changing anything. Returns its settings. */
    @WorkerThread
    fun verify(input: InputStream, passphrase: CharArray): ByteArray? {
        return try {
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

    private fun decryptAndCheck(input: InputStream, passphrase: CharArray, adjust: (T) -> Unit = {}): ByteArray? {
        val candidate = appContext.getDatabasePath(candidateName)
        candidate.parentFile?.mkdirs()
        deleteWithLogs(candidate)
        try {
            candidate.outputStream().use { EncryptedBackupEngine.decryptChunked(input, it, passphrase) }
        } catch (e: Exception) {
            throw RejectedException("Wrong passphrase or damaged file.", e)
        }
        val settings = takeSettingsOut(candidate)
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
        return settings
    }

    private fun envelopeStart(settings: ByteArray): ByteArray =
        ByteBuffer.allocate(ENVELOPE_MAGIC.size + 4 + settings.size).put(ENVELOPE_MAGIC).putInt(settings.size).put(settings).array()

    /** Leaves only the database in [file]. Null for the first format, which is nothing but the database. */
    private fun takeSettingsOut(file: File): ByteArray? {
        val database = File(file.path + "-content")
        try {
            val settings = DataInputStream(file.inputStream().buffered()).use { content ->
                val magic = ByteArray(ENVELOPE_MAGIC.size)
                runCatching { content.readFully(magic) }
                if (!magic.contentEquals(ENVELOPE_MAGIC)) return null
                val size = runCatching { content.readInt() }.getOrDefault(-1)
                if (size !in 0..MAX_SETTINGS_BYTES) throw RejectedException("This backup is from a newer version.")
                ByteArray(size).also { settings ->
                    runCatching { content.readFully(settings) }.onFailure { throw RejectedException("This backup is damaged.", it) }
                    database.outputStream().use { content.copyTo(it) }
                }
            }
            check(file.delete() && database.renameTo(file)) { "The backup could not be unpacked." }
            return settings
        } finally {
            database.delete()
        }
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

    private companion object {
        /** Starts the second format: this, the length of the settings, the settings, the database. */
        val ENVELOPE_MAGIC = "OMNIBAK2".toByteArray(Charsets.US_ASCII)
        const val MAX_SETTINGS_BYTES = 1024 * 1024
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
