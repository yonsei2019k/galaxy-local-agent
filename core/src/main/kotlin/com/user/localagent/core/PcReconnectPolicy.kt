package com.user.localagent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Worker restarts (crash recovery or a deploy) briefly fail health checks; the supervisor polls every
 * 10 s and the server starts in a few seconds. Only when the PC answered within the last 10 minutes is
 * a failure treated as a likely restart and retried; a PC that has been off is reported at once.
 */
object PcReconnectPolicy {
    const val RECENT_MILLIS=10*60_000L
    private val restartWaits=listOf(5_000L,5_000L,10_000L)
    fun retryDelays(waitForRestart:Boolean,sinceLastReachableMillis:Long):List<Long> =
        if(waitForRestart&&sinceLastReachableMillis in 0 until RECENT_MILLIS)restartWaits else emptyList()
}

/** Shares observations of the already-paired PC across transport instances. */
class PcReachability {
    class Observation(val timeMillis: Long, val network: Long?)

    private val connected = MutableStateFlow(false)
    val reachable = connected.asStateFlow()
    private val arrivals = MutableStateFlow(0L)
    val connectionEvents = arrivals.asStateFlow()
    private var last: Observation? = null

    @Synchronized
    fun lastSuccess(): Observation? = last

    @Synchronized
    fun connected(timeMillis: Long, network: Long?) {
        last = Observation(timeMillis, network)
        if (!connected.value) {
            connected.value = true
            // Separate events from the UI flag so a fast disconnect/reconnect cannot be conflated.
            arrivals.value += 1L
        }
    }

    @Synchronized
    fun disconnectedSince(previous: Observation?) {
        // A late failure should never hide a more recently verified route.
        if (last === previous) connected.value = false
    }
}
