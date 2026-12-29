package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertNotEquals
import org.junit.Test

class RemoteRelayTopicsTest {
    @Test
    fun remoteRelayClient_separatesP2cAndC2pTopics() {
        val secret = ByteArray(20) { 7 }
        val p2c = RemoteRelayClient.deriveTopicName(secret, "PAIR1", "p2c")
        val c2p = RemoteRelayClient.deriveTopicName(secret, "PAIR1", "c2p")
        assertNotEquals(p2c, c2p)
    }
}
