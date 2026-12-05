package com.user.localagent.scheduling

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PcRetryNetworkTest {
    @Test fun restoredConnectivityOnTheSameNetworkTriggersAnotherHealthCheck() = runBlocking {
        val local = PcRetryNetwork(handle = 7L, validated = false)
        val restored = local.copy(validated = true)
        val other = PcRetryNetwork(handle = 8L, validated = true)

        val changes = flowOf(null, local, local, restored, restored, null, restored, other)
            .pcRetryNetworkChanges().toList()

        assertEquals(listOf(local, restored, restored, other), changes)
    }
}
