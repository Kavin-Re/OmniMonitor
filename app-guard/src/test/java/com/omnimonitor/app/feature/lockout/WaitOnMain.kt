package com.omnimonitor.app.feature.lockout

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.robolectric.Shadows.shadowOf

/** Like `waitUntil`, which does not run what waits on the main thread. The screens' work waits there, see [ScreenWork]. */
internal fun ComposeTestRule.waitOnMain(timeoutMillis: Long = 1_000L, condition: () -> Boolean) = waitUntil(timeoutMillis) {
    shadowOf(Looper.getMainLooper()).idle()
    condition()
}
