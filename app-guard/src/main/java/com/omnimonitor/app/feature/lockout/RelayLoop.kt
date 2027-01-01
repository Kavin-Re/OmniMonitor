package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What came of one call to the relay. */
sealed interface RelayResult {
    data class Done(val tokens: List<String>) : RelayResult
    data class RateLimited(val retryAfterMs: Long) : RelayResult
    data object Failed : RelayResult

    /** Switched off, or no phone is paired. */
    data object Off : RelayResult
}

/** One pause for every caller: a relay that refuses this phone must not be asked again by another job. */
internal object RelayLimits {
    const val FIRST_WAIT_MS = 30_000L
    const val LONGEST_WAIT_MS = 15 * 60_000L

    /** A relay may ask for more than we would wait on our own, but not for a day without "Lock now". */
    const val LONGEST_ASKED_MS = 60 * 60_000L

    private var lastWaitMs = 0L
    private var freeAtElapsedMs = 0L

    @VisibleForTesting
    internal var clock: () -> Long = SystemClock::elapsedRealtime

    @VisibleForTesting
    internal var random: () -> Double = Random::nextDouble

    /** Twice the last wait, plus up to a quarter, so that phones refused together do not return together. */
    @Synchronized
    fun onRefused(askedMs: Long): RelayResult.RateLimited {
        lastWaitMs = (lastWaitMs * 2).coerceIn(FIRST_WAIT_MS, LONGEST_WAIT_MS)
        val waitMs = maxOf(lastWaitMs, askedMs.coerceAtMost(LONGEST_ASKED_MS))
        val spreadMs = waitMs + (waitMs / 4 * random()).toLong()
        freeAtElapsedMs = clock() + spreadMs
        return RelayResult.RateLimited(spreadMs)
    }

    @Synchronized
    fun onAccepted() {
        lastWaitMs = 0L
        freeAtElapsedMs = 0L
    }

    @Synchronized
    fun waitMs(): Long = (freeAtElapsedMs - clock()).coerceAtLeast(0L)

    @VisibleForTesting
    fun resetForTest() {
        onAccepted()
        clock = SystemClock::elapsedRealtime
        random = Random::nextDouble
    }
}

/**
 * Keeps the relay in step with the screen: one open connection while somebody uses the phone, and otherwise a look
 * every [DARK_POLL_MS]. "Lock now" loses nothing by that, because the phone asks at once when the screen comes on.
 */
internal class RelayLoop(
    private val screenOn: StateFlow<Boolean>,
    private val sync: suspend () -> RelayResult,
    /** Returns when the connection ends. */
    private val listen: suspend () -> RelayResult,
    /** Sends what is waiting. Asks only the database when nothing is. */
    private val push: suspend () -> RelayResult,
    private val channel: () -> String?
) {
    private var failures = 0

    suspend fun run() {
        while (true) {
            try {
                step()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The database can fail for a moment, and the relay has to go on after that.
                delay(OFF_RECHECK_MS)
            }
        }
    }

    private suspend fun step() {
        val openChannel = channel()
        if (openChannel == null) {
            delay(OFF_RECHECK_MS)
            return
        }
        var result = sync()
        if (result is RelayResult.Done) {
            if (!screenOn.value) {
                failures = 0
                withTimeoutOrNull(DARK_POLL_MS) { screenOn.first { it } }
                return
            }
            result = listenWhileScreenOn(openChannel) ?: return
        }
        when (result) {
            is RelayResult.RateLimited -> delay(result.retryAfterMs.coerceAtLeast(1_000L))
            else -> {
                val waitMs = (FIRST_RETRY_MS shl failures.coerceAtMost(5)).coerceAtMost(DARK_POLL_MS)
                failures++
                delay(waitMs)
            }
        }
    }

    /** Null when we ended it ourselves, because the screen went off or the relay settings changed. */
    private suspend fun listenWhileScreenOn(openChannel: String): RelayResult? = coroutineScope {
        var ended: RelayResult? = null
        val listener = launch { ended = listen() }
        val watcher = launch {
            val sender = launch {
                var checks = 0
                while (channel() == openChannel) {
                    delay(PUSH_CHECK_MS)
                    // A connection that holds for a minute works, whatever happened before.
                    if (++checks == 4) failures = 0
                    push()
                }
                listener.cancel()
            }
            screenOn.first { !it }
            sender.cancel()
            listener.cancel()
        }
        listener.join()
        watcher.cancel()
        ended
    }

    companion object {
        const val DARK_POLL_MS = 5 * 60_000L
        const val FIRST_RETRY_MS = 15_000L
        const val PUSH_CHECK_MS = 15_000L
        const val OFF_RECHECK_MS = 60_000L

        fun of(context: Context, screenOn: StateFlow<Boolean>) = RelayLoop(
            screenOn = screenOn,
            sync = { FamilyInbox.syncWithRelay(context) },
            listen = { RemoteRelayClient.listen(context) { FamilyInbox.receiveFromRelay(context, listOf(it)); FamilyOutbox.pushToRelay(context) } },
            push = { FamilyOutbox.pushToRelay(context) },
            channel = { RemoteRelayClient.channel(context) }
        )
    }
}
