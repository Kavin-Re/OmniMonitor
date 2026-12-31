package com.omnimonitor.app.feature.lockout

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs [tick] at once for the first request, then at most once per [gapMs].
 * Requests that arrive in between are answered together by the next run, so the last one is never lost.
 */
internal class TickGate(scope: CoroutineScope, gapMs: Long = GAP_MS, tick: suspend () -> Unit) {
    private val requests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (request in requests) {
                tick()
                delay(gapMs)
            }
        }
    }

    fun request() {
        requests.trySend(Unit)
    }

    companion object {
        /** One second of constant events then causes two ticks: one at the start and one after the last event. */
        const val GAP_MS = 1_000L
    }
}
