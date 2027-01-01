package com.omnimonitor.app.feature.lockout

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Where screens do their reading and writing. On a phone a screen then goes on with the main thread. The Compose test
 * rule goes on with the thread that did the work, so tests put it on the main thread.
 */
object ScreenWork {
    @Volatile
    var dispatcher: CoroutineDispatcher = Dispatchers.IO
        @VisibleForTesting internal set
}
