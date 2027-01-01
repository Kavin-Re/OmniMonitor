package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OwnerGateActionTest {
    @get:Rule(order = 0)
    val state = GuardStateRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** The dialog is gone long before the history row is written. The change the owner asked for must still happen. */
    @Test
    fun theActionRuns_evenWhenTheHistoryIsSlowerThanTheDialogCloses() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ParentCommandEngine.setLocalParentPin(context, "482913")
        val fake = FakeLockDao()
        val slow = object : LockDao by fake {
            override suspend fun insertLockEvent(event: LockEventEntity): Long {
                if (event.eventType == "OWNER_CHANGE") withContext(Dispatchers.IO) { delay(300) }
                return fake.insertLockEvent(event)
            }
        }
        lateinit var gate: OwnerGateState
        compose.setContent {
            gate = rememberOwnerGate(slow)
            OwnerGateDialog(gate)
        }
        var runs = 0
        compose.runOnUiThread { gate.require("Pause the game limit") { runs++ } }
        compose.waitOnMain(30_000) { gate.pending != null }
        compose.typeCode(OWNER_GATE_INPUT_TAG, "482913")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitOnMain(30_000) { gate.pending == null }
        compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).assertCountEquals(0)
        compose.waitOnMain(10_000) { runs == 1 }
        assertTrue(fake.events.any { it.eventType == "OWNER_CHANGE" && it.detail == "Pause the game limit" })
    }
}
