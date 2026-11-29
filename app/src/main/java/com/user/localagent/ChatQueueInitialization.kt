package com.user.localagent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Share a single restoration attempt. A failed attempt never leaves an unfinishable waiter. */
internal class ChatQueueInitialization(private val scope:CoroutineScope) {
    private var attempt:Deferred<Unit>?=null

    @Synchronized
    fun start(restore:suspend () -> Unit):Deferred<Unit> {
        attempt?.takeUnless {it.isCancelled}?.let {return it}
        val next=scope.async(start=CoroutineStart.LAZY) {restore()}
        attempt=next
        next.start()
        return next
    }
}
