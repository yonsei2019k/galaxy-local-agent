package com.user.localagent.scheduling

import android.content.Intent
import com.user.localagent.core.ScheduledReadRequest
import com.user.localagent.core.ScheduledReadScope
import com.user.localagent.core.ScheduledReadPolicy
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class ScheduledReadRestoreTest {
    private val scope = ScheduledReadScope("qa-room", "qa-branch", null, 0, 0)

    private fun plan(due: Long) =
        ScheduledReadRequest("시각 조회", "현재 시각을 확인해 줘", due, "get_current_datetime", scope)

    @Test fun completedCancellationPreventsRearmingFromAnOlderSnapshot() = runBlocking {
        val target = plan(5000)
        val sibling = plan(1000)
        val targetId = target.idFor("target-request")
        val siblingId = sibling.idFor("sibling-request")
        val reservations = mapOf(targetId to target, siblingId to sibling)
        val snapshot = reservations.toList()
        val pending = reservations.keys.toMutableSet()
        val jobs = mutableMapOf(targetId to target.atEpochMillis)
        val attempts = mutableListOf<String>()
        val recovery = ScheduledReadRecovery({ id -> ScheduledReadPolicy.SCHEDULED.takeIf { id in pending } }) { id, due, _ ->
            attempts += id
            jobs.putIfAbsent(id, due)
        }

        recovery.cancel {
            pending.remove(targetId)
            jobs.remove(targetId)
        }
        assertEquals(true, restoreScheduledEntries(snapshot, { (workId, request) ->
            recovery.rearm(workId, request.atEpochMillis, rebaseClock = true)
        }) { throw AssertionError(it) })

        assertEquals(listOf(siblingId), attempts)
        assertEquals(mapOf(siblingId to sibling.atEpochMillis), jobs)
    }

    @Test fun cancellationWaitsForInFlightRearmAndRemovesTheSameUniqueJob() = runBlocking {
        val target = plan(5000)
        val id = target.idFor("target-request")
        val jobs = mutableMapOf<String, Long>()
        val enqueueStarted = CompletableDeferred<Unit>()
        val finishEnqueue = CompletableDeferred<Unit>()
        val recovery = ScheduledReadRecovery({ workId -> if (workId == id) ScheduledReadPolicy.SCHEDULED else null }) { workId, due, _ ->
            enqueueStarted.complete(Unit)
            finishEnqueue.await()
            jobs[workId] = due
        }

        val restore = launch { recovery.rearm(id, target.atEpochMillis) }
        enqueueStarted.await()
        val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
            recovery.cancel { assertEquals(target.atEpochMillis, jobs.remove(id)) }
        }
        assertFalse(cancel.isCompleted)
        finishEnqueue.complete(Unit)
        restore.join()
        cancel.join()
        assertEquals(emptyMap<String, Long>(), jobs)
    }

    @Test fun enqueueFailurePreservesTheOtherReservationAndItsDueTime() = runBlocking {
        val failure = IOException("synthetic enqueue failure")
        val attempts = mutableListOf<Pair<String, Long>>()
        val failures = mutableListOf<Exception>()
        val results = restoreScheduledEntries(listOf("first" to 1000L, "second" to 5000L, "already-queued" to 0L), { (id, due) ->
            attempts += id to due
            if (id == "first") throw failure
        }, { failures += it })
        assertFalse(results)
        assertEquals(listOf("first" to 1000L, "second" to 5000L, "already-queued" to 0L), attempts)
        assertEquals(listOf(failure), failures)
    }

    @Test fun wallClockRestoreRefreshesOnlyReservationsThatHaveNotDispatched() = runBlocking {
        val states = mapOf("future" to ScheduledReadPolicy.SCHEDULED, "due" to ScheduledReadPolicy.SCHEDULED,
            "queued" to "queued", "active" to "running", "finished" to "completed", "cancelled" to "cancelled")
        val attempts = mutableListOf<Triple<String, Long, Boolean>>()
        val recovery = ScheduledReadRecovery(states::get) { id, due, replace -> attempts += Triple(id, due, replace) }

        for ((id, due) in listOf("future" to 5000L, "due" to 1000L, "queued" to 1000L, "active" to 1000L,
            "finished" to 1000L, "cancelled" to 1000L)) {
            recovery.rearm(id, due, rebaseClock = true)
        }

        assertEquals(listOf(Triple("future", 5000L, true), Triple("due", 1000L, true),
            Triple("queued", 0L, false), Triple("active", 0L, false)), attempts)
        attempts.clear()
        recovery.rearm("future", 5000L)
        assertEquals(listOf(Triple("future", 5000L, false)), attempts)
    }

    @Test fun updateAndClockChangeCoalesceIndependentlyAndPreserveLegacyWork() {
        val legacyName = "restore-local-reminders"
        val startupEvents = listOf(Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED)
        val clockEvents = listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)

        for (events in listOf(startupEvents + clockEvents, clockEvents + startupEvents)) {
            val queued = mutableMapOf(legacyName to true)
            for (action in events) {
                val trigger = checkNotNull(ScheduleRestoreTrigger.fromAction(action))
                queued[trigger.workName] = trigger.rebaseClock
            }
            assertEquals(3, queued.size)
            assertEquals(true, queued.remove(legacyName))
            assertEquals(listOf(false, true), queued.values.sorted())
        }
        assertEquals(null, ScheduleRestoreTrigger.fromAction(Intent.ACTION_SCREEN_ON))
        assertEquals(null, ScheduleRestoreTrigger.fromAction(null))
    }

    @Test fun cancellationStopsWithoutStartingTheNextReservation() = runBlocking {
        val cancel = CancellationException("stop restore")
        val attempts = mutableListOf<String>()
        val failures = mutableListOf<Exception>()
        try {
            restoreScheduledEntries(listOf("first" to 1000L, "second" to 5000L), { (id, _) ->
                attempts += id
                throw cancel
            }, { failures += it })
            fail("Cancellation should propagate")
        } catch (observed: CancellationException) {
            assertSame(cancel, observed)
        }
        assertEquals(listOf("first"), attempts)
        assertEquals(emptyList<Exception>(), failures)
    }
}
