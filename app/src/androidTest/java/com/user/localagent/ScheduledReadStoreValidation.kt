package com.user.localagent

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.await
import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.data.ChatStore
import com.user.localagent.data.LocalDatabase
import com.user.localagent.data.LocalRepository
import com.user.localagent.data.ProjectSettings
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduledReadStoreValidation {
    @Test fun rearmingMissingAndroidWorkKeepsOnePendingOccurrence() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = (context.applicationContext as LocalAgentApplication).container
        val chat = app.repository.chat
        val system = WorkManager.getInstance(context)
        val project = chat.createProject("QA schedule recovery ${UUID.randomUUID()}",
            ProjectSettings(memoryMode = "off", useOwnerMemory = false, learnOwnerFacts = false))
        val room = chat.createThread(project.id, "QA schedule recovery")
        val registration = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
        var id: String? = null
        try {
            val due = System.currentTimeMillis() + 120_000
            val row = chat.scheduleRead(registration.id, "Synthetic clock", "Read device clock once", due,
                ScheduledReadPolicy.CLOCK_TOOL, clockReceiptOnly = true)
            id = row.id
            fun pending() = system.getWorkInfosForUniqueWork(row.id).get(5, TimeUnit.SECONDS)
                .filterNot { it.state.isFinished }

            assertTrue(pending().isEmpty())
            app.scheduledReads.restore()
            val armed = pending().single()
            app.scheduledReads.restore()
            assertEquals(armed.id, pending().single().id)
            assertEquals(row, chat.run(row.id))
        } finally {
            withContext(NonCancellable) {
                id?.let { schedule ->
                    chat.cancelScheduledRead(registration.id, schedule)
                    system.cancelUniqueWork(schedule).await()
                }
                chat.updateRun(registration.id, "completed")
                chat.deleteProject(project.id)
                check(chat.thread(room.id) == null && chat.project(project.id) == null)
            }
        }
    }

    @Test fun sameOccurrenceStartsOnceAndOnlyItsRoomCanStopIt() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val owner = chat.createThread(title="Scheduled fixture A")
            val other = chat.createThread(title="Scheduled fixture B")
            val original = chat.startRun(chat.createRun(owner.id,owner.activeBranchId).id)
            val outside = chat.startRun(chat.createRun(other.id,other.activeBranchId).id)
            val due = System.currentTimeMillis()+60_000
            suspend fun register()=chat.scheduleRead(original.id,"Fixture","Original request",due,"search_notes")
            val scheduled = register()
            assertEquals(scheduled.id,register().id)
            assertEquals(listOf(scheduled.id to due),chat.pendingScheduledReadWakeups())
            assertEquals(ScheduledReadPolicy.SCHEDULED,chat.promoteScheduledRead(scheduled.id,due-1)?.status)
            assertTrue(runCatching { chat.cancelScheduledRead(outside.id,scheduled.id) }.isFailure)
            val queued = checkNotNull(chat.promoteScheduledRead(scheduled.id,due))
            assertEquals("queued",queued.status)
            assertEquals(listOf(scheduled.id to 0L),chat.pendingScheduledReadWakeups())
            assertEquals(queued.userMessageId,chat.promoteScheduledRead(scheduled.id,due)?.userMessageId)
            assertEquals("Original request",QueuedChatRequest.fromJson(queued.contextJson).text)
            chat.startRun(queued.id)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
            assertEquals(ScheduledReadPolicy.STOP_REQUESTED,chat.cancelScheduledRead(original.id,queued.id).errorCode)
            assertTrue(runCatching { chat.verifyScheduledRead(queued.id,owner.id) }.isFailure)
            chat.recoverInterruptedRuns()
            assertEquals("cancelled",chat.promoteScheduledRead(queued.id,due)?.status)
        }
    }

    @Test fun cancelledAndRevokedOccurrencesNeverEnterTheQueue() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val project=chat.createProject("Scheduled fixture project")
            val owner=chat.createThread(project.id,"Scheduled fixture")
            val original=chat.startRun(chat.createRun(owner.id,owner.activeBranchId).id)
            val due=System.currentTimeMillis()+60_000
            val revoked=chat.scheduleRead(original.id,"Revoked","Read notes",due,"search_notes")
            val cancelled=chat.scheduleRead(original.id,"Cancelled","Read time",due,"get_current_datetime")
            assertEquals("cancelled",chat.cancelScheduledRead(original.id,cancelled.id).status)
            chat.updateProject(project.id,settings=ProjectSettings(disabledTools=setOf("search_notes")))
            assertEquals("scheduled_scope_changed",chat.promoteScheduledRead(revoked.id,due)?.errorCode)
            assertEquals("cancelled",chat.promoteScheduledRead(cancelled.id,due)?.status)
            assertTrue(chat.queuedRuns().isEmpty())
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
        }
    }

    @Test fun stopBlocksBothAnswerPathsAndPreservesEarlierChunks() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(title = "Scheduled cancellation output fixture")
            val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val due = System.currentTimeMillis() + 60_000
            val scheduled = chat.scheduleRead(owner.id, "Fixture", "Read time", due, "get_current_datetime")
            assertEquals("queued", chat.promoteScheduledRead(scheduled.id, due)?.status)
            chat.startRun(scheduled.id)
            val message = chat.beginAssistant(scheduled.id)
            val segment = chat.beginSegment(scheduled.id, message.id, 1)
            chat.appendChunk(scheduled.id, message.id, segment.id, 0, "Recorded before stop")

            val stopping = chat.cancelScheduledRead(owner.id, scheduled.id)
            assertEquals("running", stopping.status)
            assertEquals(ScheduledReadPolicy.STOP_REQUESTED, stopping.errorCode)
            assertTrue(runCatching {
                chat.appendChunk(scheduled.id, message.id, segment.id, 1, "Late answer")
            }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching {
                chat.beginSegment(scheduled.id, message.id, 2)
            }.exceptionOrNull() is CancellationException)
            chat.finishSegment(segment.id, "cancelled")
            assertTrue(runCatching {
                chat.writeRunAnswer(scheduled.id, "Late completion")
            }.exceptionOrNull() is CancellationException)

            assertEquals("Recorded before stop", chat.fullMessageText(message.id))
            val closed = chat.updateRun(scheduled.id, "completed")
            assertEquals("cancelled", closed.status)
            assertEquals(ScheduledReadPolicy.STOP_REQUESTED, closed.errorCode)
        }
    }

    private suspend fun isolated(block:suspend (ChatStore)->Unit) {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="scheduled-read-qa-"+UUID.randomUUID()+".db"
        val key=ByteArray(32).also {SecureRandom().nextBytes(it)}
        System.loadLibrary("sqlcipher")
        val db=Room.databaseBuilder(context,LocalDatabase::class.java,name)
            .openHelperFactory(SupportOpenHelperFactory(key.clone())).build()
        try {block(LocalRepository(db).chat)} finally {
            db.close();key.fill(0);check(name.startsWith("scheduled-read-qa-"));context.deleteDatabase(name)
        }
    }
}
