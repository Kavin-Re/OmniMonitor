package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.resilience.DatabaseBackup
import java.io.InputStream
import kotlinx.coroutines.runBlocking

object GuardBackup {
    data class RestoreResult(val authenticatorMustBeSetUpAgain: Boolean)

    fun of(context: Context) = DatabaseBackup(
        context = context,
        databaseName = AppDatabase.DB_NAME,
        open = { name -> AppDatabase.build(context, name) },
        replaceWhileClosed = AppDatabase::replaceWhileClosed
    )

    /** Call only after the owner unlocked. Restart the process when this returns. */
    suspend fun restore(
        context: Context,
        input: InputStream,
        passphrase: CharArray,
        canUnwrapSecret: (com.omnimonitor.app.core.database.entity.TotpConfigEntity) -> Boolean = {
            runCatching { TotpEngine.unwrapSecretWithKeystore(it) }.isSuccess
        }
    ): RestoreResult {
        val backup = of(context)
        val copy = input.readBytes()
        // Check first, so that a bad file never releases a lock.
        backup.verify(copy.inputStream(), passphrase)
        // The list of suspended apps is about to be replaced, so undo the suspensions while it is still known.
        GameLockoutCoordinator.releaseAllLocks(context)
        var secretLost = false
        backup.restore(copy.inputStream(), passphrase) { db ->
            runBlocking {
                val config = db.lockDao().getTotpConfig()
                if (config != null && config.enabled && !canUnwrapSecret(config)) {
                    // The secret was encrypted by another phone's Keystore, so no code would ever match here.
                    db.lockDao().upsertTotpConfig(config.copy(enabled = false))
                    secretLost = true
                }
            }
        }
        return RestoreResult(secretLost)
    }
}
