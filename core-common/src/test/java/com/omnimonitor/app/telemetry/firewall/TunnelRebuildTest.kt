package com.omnimonitor.app.telemetry.firewall

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TunnelRebuildTest {
    @Test
    fun aPolicyChangeRebuildsOnlyWhileNamesAreFiltered() = runBlocking {
        val state = MutableStateFlow(FirewallState(isActive = true, dnsSinkholeMode = false))
        val epoch = MutableStateFlow(0L)
        var rebuilds = 0
        val watcher = launch(Dispatchers.Unconfined) { LocalFirewallVpnService.rebuildReasons(state, epoch).collect { rebuilds++ } }
        epoch.value++
        assertEquals("other connections are left alone", 0, rebuilds)
        state.value = state.value.copy(dnsSinkholeMode = true)
        assertEquals(1, rebuilds)
        epoch.value++
        assertEquals(2, rebuilds)
        state.value = state.value.copy(bypassedByPrivateDns = true)
        assertEquals("nothing the tunnel depends on", 2, rebuilds)
        watcher.cancel()
    }
}
