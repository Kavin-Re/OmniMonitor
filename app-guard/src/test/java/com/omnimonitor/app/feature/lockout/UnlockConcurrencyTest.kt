package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UnlockConcurrencyTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()

    @Before
    fun setUp() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
    }

    private fun enterAtOnce(times: Int, code: String) = runBlocking {
        List(times) {
            async(Dispatchers.IO) {
                TotpVerificationService.verifyWithPinOrTotp(context, dao, code, 1_800_000_000_000L, 1_000L)
            }
        }.awaitAll()
    }

    @Test
    fun aRecoveryCodeSentManyTimesAtOnce_worksOnce() {
        repeat(5) {
            runBlocking { OwnerSetupSecrets.createRecoveryCodes(dao) }
            val results = enterAtOnce(8, OwnerSetupSecrets.recoveryCodes.value.first())
            assertEquals(1, results.count { it.authorized })
        }
    }

    @Test
    fun wrongPinsSentAtOnce_allCountTowardsTheLock() {
        repeat(5) {
            ParentCommandEngine.resetLocalPinFailures(context)
            enterAtOnce(5, "1111")
            assertTrue(enterAtOnce(1, "4829").single().message.startsWith("Entry is paused"))
        }
    }
}
