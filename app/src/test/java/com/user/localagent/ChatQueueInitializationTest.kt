package com.user.localagent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChatQueueInitializationTest {
    @Test fun failedRestoreCompletesEveryWaiterAndTheNextAttemptCanSucceed()=runBlocking {
        val owner=CoroutineScope(coroutineContext+SupervisorJob())
        try {
            val initialization=ChatQueueInitialization(owner)
            val proceed=CompletableDeferred<Unit>()
            val first=initialization.start {proceed.await();error("synthetic database error")}
            assertSame(first,initialization.start {error("duplicate restore")})
            proceed.complete(Unit)
            assertEquals("synthetic database error",runCatching {first.await()}.exceptionOrNull()?.message)
            var restored=false
            val retry=initialization.start {restored=true}
            retry.await()
            assertTrue(restored)
            assertSame(retry,initialization.start {error("completed restore ran again")})
        } finally {owner.cancel()}
    }
}
