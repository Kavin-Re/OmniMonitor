package com.omnimonitor.app.telemetry.firewall

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One open tunnel. [read] runs until [wake] is called, and only then may [close] release the descriptors. */
internal interface TunnelSession {
    suspend fun read()
    fun wake()
    fun close()
}

/** Keeps at most one tunnel open, with one reader. */
internal class TunnelReader(private val scope: CoroutineScope) {
    private val lock = Mutex()
    private var session: TunnelSession? = null
    private var job: Job? = null

    /** Stops the current reader before [open] creates the next tunnel, so a descriptor number is never read twice. */
    suspend fun replace(open: () -> TunnelSession?) = lock.withLock {
        stopReader()
        val next = open() ?: return@withLock
        session = next
        job = scope.launch { next.read() }
    }

    suspend fun stop() = lock.withLock { stopReader() }

    private suspend fun stopReader() {
        job?.cancel()
        session?.wake()
        job?.let { withTimeoutOrNull(1_000L) { it.join() } }
        session?.close()
        job = null
        session = null
    }
}
