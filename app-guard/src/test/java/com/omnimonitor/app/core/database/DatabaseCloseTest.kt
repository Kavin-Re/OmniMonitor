package com.omnimonitor.app.core.database

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.feature.lockout.GuardStateRule
import kotlin.concurrent.thread
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DatabaseCloseTest {
    @get:Rule val state = GuardStateRule()

    /** Room opens and closes with its two locks in opposite order, so closing during the first read stopped both for good. */
    @Test
    fun closingWhileTheFirstReadOpensTheDatabase_doesNotFreeze() {
        val context: Application = ApplicationProvider.getApplicationContext()
        repeat(150) { n ->
            val db = AppDatabase.getInstance(context)
            val reader = thread(isDaemon = true) { runCatching { db.openHelper.writableDatabase } }
            val closer = thread(isDaemon = true) {
                Thread.sleep(n % 15 / 5L, n % 5 * 200_000)
                AppDatabase.replaceWhileClosed { }
            }
            closer.join(10_000)
            reader.join(10_000)
            assertFalse("frozen in round $n", closer.isAlive || reader.isAlive)
        }
    }
}
