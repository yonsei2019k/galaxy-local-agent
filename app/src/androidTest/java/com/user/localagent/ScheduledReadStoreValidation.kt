package com.user.localagent

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.WorkInfo
import androidx.work.NetworkType
import androidx.work.await
import com.user.localagent.core.DailyReadSchedule
import com.user.localagent.core.ScheduledGmailBinding
import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.core.ScheduledReadRequest
import com.user.localagent.core.ScheduledReadToolCatalog
import com.user.localagent.core.HarnessStep
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.StepEvidence
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import com.user.localagent.inference.GenerationEvidence
import com.user.localagent.inference.GenerationStopReason
import com.user.localagent.inference.GenerationSummary
import com.user.localagent.inference.InferenceOptions
import com.user.localagent.data.ChatStore
import com.user.localagent.data.LocalDatabase
import com.user.localagent.data.LocalRepository
import com.user.localagent.data.ProjectSettings
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduledReadStoreValidation {
    @Test fun coordinatorRedeliversOriginalClockCardWithoutAnotherClockExecution() = runBlocking(Dispatchers.IO) {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val app=(context.applicationContext as LocalAgentApplication).container
        val chat=app.repository.chat
        val project=chat.createProject("QA orphan clock ${UUID.randomUUID()}",
            ProjectSettings(memoryMode="off",useOwnerMemory=false,learnOwnerFacts=false))
        val room=chat.createThread(project.id,"QA orphan clock")
        val owner=chat.startRun(chat.createRun(room.id,room.activeBranchId).id)
        var schedule:String?=null
        try {
            val due=System.currentTimeMillis()+60_000
            val tool=ScheduledReadPolicy.CLOCK_TOOL
            val id=chat.scheduleRead(owner.id,"Fixture","Read device clock exactly once",due,tool,true).id
            schedule=id
            val queued=checkNotNull(chat.promoteScheduledRead(id,due))
            val original=QueuedChatRequest.fromJson(queued.contextJson)
            val output=chat.beginAssistant(id)
            chat.startRun(id)
            val call=ToolCall(UUID.randomUUID().toString(),tool,buildJsonObject {})
            val result=ToolResult(call.id,true,"2026-03-04T05:06:07+09:00[Asia/Seoul]",VerificationState.VERIFIED,"fixture")
            val marker=checkNotNull(ScheduledClockObservation.capture(original,ObservedToolOutcome(call,result)))
            val afterRead=original.copy(previousSteps=listOf(HarnessStep(call,StepEvidence(tool,result.verification,"fixture"))))
            chat.updateRunContext(id,JsonObject(Json.parseToJsonElement(afterRead.toJson()).jsonObject +
                (ScheduledClockObservation.KEY to marker)).toString())
            app.scopedRuns.deliverScheduledRead(id)
            app.scopedRuns.deliverScheduledRead(id)
            withTimeout(60_000L) {chat.awaitScheduledRead(id)}
            val finished=checkNotNull(chat.run(id))
            assertEquals("completed",finished.status)
            assertEquals(output.id,chat.assistantForRun(id)?.id)
            val card=checkNotNull(ObservedResultCards.read(Json.parseToJsonElement(finished.contextJson).jsonObject)).single()
            assertTrue(card.toString().contains("05:06:07"))
            assertEquals(1,QueuedChatRequest.fromJson(finished.contextJson).previousSteps.count {it.tool==tool})
            assertTrue(app.repository.workTrace.page(room.id,id).events.none {
                it.event.toolName==tool && it.event.code==com.user.localagent.data.WorkTraceCode.TOOL_STARTED
            })
        } finally {
            withContext(NonCancellable) {
                schedule?.let {id->
                    app.scopedRuns.cancelScheduledRead(owner.id,id)
                    WorkManager.getInstance(context).cancelUniqueWork(id).await()
                }
                chat.updateRun(owner.id,"completed")
                chat.deleteProject(project.id)
            }
        }
    }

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
            assertEquals(listOf(scheduled.id to 0L),chat.pendingScheduledReadWakeups())
            assertEquals(ScheduledReadPolicy.STOP_REQUESTED,chat.cancelScheduledRead(original.id,queued.id).registration.errorCode)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
            assertTrue(runCatching { chat.verifyScheduledRead(queued.id,owner.id) }.isFailure)
            chat.recoverInterruptedRuns()
            assertEquals("cancelled",chat.promoteScheduledRead(queued.id,due)?.status)
        }
    }

    @Test fun stoppingObserverAndRedeliveringOrphanPreserveSingleOccurrence() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room=chat.createThread(title="Scheduled preemption")
            val caller=chat.startRun(chat.createRun(room.id,room.activeBranchId).id)
            val due=System.currentTimeMillis()+60_000
            val id=chat.scheduleRead(caller.id,"Test clock","Check the clock",due,ScheduledReadPolicy.CLOCK_TOOL,true).id
            chat.updateRun(caller.id,"completed")
            val queued=checkNotNull(chat.promoteScheduledRead(id,due))
            val output=chat.beginAssistant(id)
            val running=chat.startRun(id)
            coroutineScope {
                val observer=launch(start=CoroutineStart.UNDISPATCHED){chat.awaitScheduledRead(id)}
                observer.cancelAndJoin()
            }
            assertEquals(running,chat.run(id))
            assertEquals(running,chat.promoteScheduledRead(id,due))
            assertEquals(0,chat.recoverInterruptedRuns(setOf(id)))
            assertEquals(running,chat.run(id))
            val restored=checkNotNull(chat.recoverOrphanedRun(running))
            assertEquals("queued",restored.status)
            assertEquals(queued.userMessageId,restored.userMessageId)
            assertEquals(output.id,chat.beginAssistant(id).id)
            assertNull(chat.recoverOrphanedRun(running))
            assertEquals(1,chat.queuedRuns().count {it.id==id})
            chat.startRun(id)
            assertTrue(runCatching {chat.startRun(id)}.isFailure)
            chat.verifyScheduledRead(id,room.id)
            chat.interruptScheduledRead(id,room.id)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
            chat.recoverInterruptedRuns()
            assertEquals("cancelled",chat.run(id)?.status)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
        }
    }

    @Test fun orphanWithVerifiedReadResumesOnlyItsSavedTextAndRevocationWins() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val project=chat.createProject("Scheduled orphan scope")
            val room=chat.createThread(project.id,"Scheduled partial")
            val caller=chat.startRun(chat.createRun(room.id,room.activeBranchId).id)
            val due=System.currentTimeMillis()+60_000
            val tool=ScheduledReadPolicy.CLOCK_TOOL
            val id=chat.scheduleRead(caller.id,"Test clock","Explain the clock result",due,tool).id
            val queued=checkNotNull(chat.promoteScheduledRead(id,due))
            val request=QueuedChatRequest.fromJson(queued.contextJson)
            val step=HarnessStep(tool,buildJsonObject {},StepEvidence(tool,VerificationState.VERIFIED,"fixture"))
            chat.startRun(id)
            chat.updateRunContext(id,request.copy(previousSteps=listOf(step)).toJson())
            val output=chat.beginAssistant(id)
            val first=chat.beginSegment(id,output.id,1)
            val cursor=ContinuationSnapshot(output.id,"gemma-e2b","Explain the clock result","",emptyList(),InferenceOptions(),2)
            chat.checkpointScheduledAnswer(id,request.copy(continuation=cursor).toJson())
            chat.appendChunk(id,output.id,first.id,0,"First part.")
            chat.recoverInterruptedRuns()
            val restored=checkNotNull(chat.run(id))
            assertEquals("queued",restored.status)
            val pending=QueuedChatRequest.fromJson(restored.contextJson)
            assertFalse(pending.allowTools)
            assertEquals(cursor.messageId,pending.continuation?.messageId)
            assertEquals(tool,pending.previousSteps.single().tool)
            assertEquals("First part.",chat.fullMessageText(output.id))
            chat.startRun(id)
            val secondRecovery=checkNotNull(chat.recoverOrphanedRun(checkNotNull(chat.run(id))))
            assertEquals("queued",secondRecovery.status)
            assertFalse(QueuedChatRequest.fromJson(secondRecovery.contextJson).allowTools)
            chat.startRun(id)
            assertTrue(runCatching {chat.appendChunk(id,output.id,first.id,1,"stale bytes")}.isFailure)
            val second=chat.beginSegment(id,output.id,2)
            chat.appendChunk(id,output.id,second.id,0," Second part.")
            assertEquals("First part. Second part.",chat.fullMessageText(output.id))
            chat.updateProject(project.id,settings=ProjectSettings(disabledTools=setOf(tool)))
            chat.recoverInterruptedRuns()
            assertEquals("scheduled_scope_changed",chat.run(id)?.errorCode)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
        }
    }

    @Test fun sealedWriterOnlyContinuesWithBoundOutputLimitEvidence() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            data class Case(val reason:GenerationStopReason?,val cap:Boolean?=null,val resume:Boolean=false,
                val nextPart:Int=2,val segmentStatus:String="completed")
            val cases=listOf(
                Case(GenerationStopReason.EOG),Case(GenerationStopReason.EOG,true),
                Case(GenerationStopReason.SDK_DONE_UNKNOWN),Case(GenerationStopReason.SDK_DONE_UNKNOWN,false),
                Case(GenerationStopReason.CANCELLED),Case(GenerationStopReason.CONTEXT_REJECTED),
                Case(GenerationStopReason.RESOURCE_LIMIT,true),Case(GenerationStopReason.ENGINE_ERROR),
                Case(null), // process died after sealing the segment, before checkpointing its finish reason
                Case(null,segmentStatus="interrupted"), // manual/resource pause predates orphan recovery
                Case(GenerationStopReason.MAX_OUTPUT,nextPart=3),
                Case(GenerationStopReason.MAX_OUTPUT,resume=true),
                Case(GenerationStopReason.SDK_DONE_UNKNOWN,true,resume=true),
            )
            val room=chat.createThread(title="Scheduled finish boundaries")
            val owner=chat.startRun(chat.createRun(room.id,room.activeBranchId).id)
            val baseDue=System.currentTimeMillis()+60_000
            val tool=ScheduledReadPolicy.CLOCK_TOOL
            for((index,case) in cases.withIndex()) {
                val due=baseDue+index
                val prompt="Explain fixture $index"
                val id=chat.scheduleRead(owner.id,"Fixture",prompt,due,tool).id
                val request=QueuedChatRequest.fromJson(checkNotNull(chat.promoteScheduledRead(id,due)).contextJson)
                chat.startRun(id)
                val proof=HarnessStep(tool,buildJsonObject {},StepEvidence(tool,VerificationState.VERIFIED,"fixture"))
                chat.updateRunContext(id,request.copy(previousSteps=listOf(proof)).toJson())
                val output=chat.beginAssistant(id)
                val segment=chat.beginSegment(id,output.id,1)
                val cursor=ContinuationSnapshot(output.id,"gemma-e2b",prompt,"",emptyList(),InferenceOptions(),case.nextPart)
                chat.checkpointScheduledAnswer(id,checkNotNull(writerCheckpoint(request,cursor,null)))
                chat.appendChunk(id,output.id,segment.id,0,"Saved output.")
                chat.finishSegment(segment.id,case.segmentStatus)
                case.reason?.let {reason->
                    val finish=GenerationSummary("fixture",reason,GenerationEvidence.HOST,case.cap,512)
                    chat.checkpointScheduledAnswer(id,checkNotNull(writerCheckpoint(request,cursor,finish)))
                }
                val restored=checkNotNull(chat.recoverOrphanedRun(checkNotNull(chat.run(id))))
                assertEquals(case.toString(),if(case.resume)"queued" else "interrupted",restored.status)
                assertEquals(case.toString(),case.resume,chat.queuedRuns().any {it.id==id})
                assertEquals(case.toString(),"Saved output.",chat.fullMessageText(output.id))
                assertEquals(segment.id,chat.segmentsForMessage(output.id).single().id)
                if(case.resume) {
                    assertFalse(QueuedChatRequest.fromJson(restored.contextJson).allowTools)
                    val started=chat.startRun(id)
                    assertEquals("queued",chat.recoverOrphanedRun(started)?.status)
                }else assertEquals("scheduled_output_unconfirmed",restored.errorCode)
            }
        }
    }

    @Test fun processDeathBeforeReadReusesBothMessagesAndNeverReplaysPublishedOutput() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(title="Scheduled recovery")
            val owner = chat.startRun(chat.createRun(room.id,room.activeBranchId).id)
            val due = System.currentTimeMillis()+120_000
            val schedule = chat.scheduleRead(owner.id,"Clock","Clock once",due,ScheduledReadPolicy.CLOCK_TOOL,clockReceiptOnly=true)
            val queued = checkNotNull(chat.promoteScheduledRead(schedule.id,due))
            val answer = chat.beginAssistant(schedule.id)
            val started = chat.startRun(schedule.id)
            val recovered = checkNotNull(chat.recoverOrphanedRun(started))
            assertEquals("queued",recovered.status)
            assertEquals(queued.contextJson,recovered.contextJson)
            assertEquals(queued.userMessageId,recovered.userMessageId)
            assertEquals(answer.id,chat.beginAssistant(schedule.id).id)
            assertNull(chat.recoverOrphanedRun(started))
            chat.startRun(schedule.id)
            chat.verifyScheduledRead(schedule.id,room.id)
            chat.writeRunAnswer(schedule.id,"Saved clock result")
            chat.recoverInterruptedRuns()
            assertEquals("interrupted",chat.run(schedule.id)?.status)
            assertEquals("Saved clock result",chat.fullMessageText(answer.id))
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
        }
    }

    @Test fun orphanedReadCannotUseRevokedAuthority() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val project = chat.createProject("Scheduled scope change")
            val room = chat.createThread(project.id,"Clock scope")
            val owner = chat.startRun(chat.createRun(room.id,room.activeBranchId).id)
            val due = System.currentTimeMillis()+120_000
            val schedule = chat.scheduleRead(owner.id,"Notes","Read my notes",due,"search_notes")
            chat.promoteScheduledRead(schedule.id,due)
            val started = chat.startRun(schedule.id)
            chat.updateProject(project.id,settings=ProjectSettings(disabledTools=setOf("search_notes")))
            assertEquals("scheduled_scope_changed",chat.recoverOrphanedRun(started)?.errorCode)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
        }
    }

    @Test fun futureReminderRepairsMissingAndObsoleteWorkOnce() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = (context.applicationContext as LocalAgentApplication).container
        val system = WorkManager.getInstance(context)
        val due = System.currentTimeMillis()+TimeUnit.HOURS.toMillis(4)
        val record = app.repository.saveReminder("QA future reminder",due)
        val workName = "reminder-delivery-${record.id}"
        fun active() = system.getWorkInfosForUniqueWork(workName).get(5,TimeUnit.SECONDS).filterNot { it.state.isFinished }
        try {
            assertFalse(app.scheduler.verifyScheduled(record))
            assertTrue(app.scheduler.restorePending(onlyMissing=true))
            val first = active().single().id
            val edited = app.repository.saveReminder("QA edited reminder",due+60_000,record.group,record.id,record.updatedAt)
            assertFalse(app.scheduler.verifyScheduled(edited))
            assertTrue(app.scheduler.restorePending(onlyMissing=true))
            val current = active().single().id
            assertNotEquals(first,current)
            assertTrue(app.scheduler.verifyScheduled(edited))
            assertTrue(app.scheduler.restorePending(onlyMissing=true))
            assertEquals(current,active().single().id)
        } finally {
            app.scheduler.withMutation {
                app.repository.deleteReminder(record.id)
                app.scheduler.cancel(record.id)
            }
            system.cancelUniqueWork(workName).await()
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
            assertEquals("cancelled",chat.cancelScheduledRead(original.id,cancelled.id).registration.status)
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
            val request=QueuedChatRequest.fromJson(checkNotNull(chat.run(scheduled.id)).contextJson)
            val savedText=ContinuationSnapshot(message.id,"gemma-e2b","Read time","",emptyList(),InferenceOptions(),2)
            chat.checkpointScheduledAnswer(scheduled.id,request.copy(continuation=savedText).toJson())
            chat.appendChunk(scheduled.id, message.id, segment.id, 0, "Recorded before stop")

            val stopping = chat.cancelScheduledRead(owner.id, scheduled.id).registration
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
            assertTrue(runCatching {chat.queueResumeRun(closed.id)}.isFailure)

            val other=chat.scheduleRead(owner.id,"Second clock","Read time",due+1,"get_current_datetime").id
            val pending=checkNotNull(chat.promoteScheduledRead(other,due+1))
            val otherMessage=chat.beginAssistant(other)
            chat.startRun(other)
            val initial=QueuedChatRequest.fromJson(pending.contextJson)
            val proof=HarnessStep("get_current_datetime",buildJsonObject {},StepEvidence("get_current_datetime",VerificationState.VERIFIED,"fixture"))
            chat.updateRunContext(other,initial.copy(previousSteps=listOf(proof)).toJson())
            chat.checkpointScheduledAnswer(other,initial.copy(continuation=savedText.copy(messageId=otherMessage.id)).toJson())
            chat.updateRun(other,"paused")
            chat.queueResumeRun(other)
            assertEquals("cancelled",chat.cancelScheduledRead(owner.id,other).registration.status)
            assertTrue(chat.queuedRuns().none {it.id==other})
        }
    }

    @Test fun listsOnlyPendingRegistrationsInTheCurrentConversation() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(null, "QA saved schedule")
            val sibling = chat.createThread(null, "QA unrelated saved schedule")
            val caller = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val other = chat.startRun(chat.createRun(sibling.id, sibling.activeBranchId).id)
            val due = System.currentTimeMillis() + 60_000L
            val tool = ScheduledReadPolicy.CLOCK_TOOL
            val first = chat.scheduleRead(caller.id, "First", "Private original", due, tool)
            val second = chat.scheduleRead(caller.id, "Second", "Another private original", due + 1, tool)
            chat.scheduleRead(other.id, "Foreign", "Unrelated private original", due, tool)

            val (page, next) = chat.listScheduledReads(caller.id, limit = 1, offset = 0)
            val (tail, last) = chat.listScheduledReads(caller.id, limit = 1, offset = checkNotNull(next))
            assertEquals(setOf(first.id, second.id), (page + tail).map { it.id }.toSet())
            assertEquals(setOf(due, due + 1), (page + tail).map { it.dueAt }.toSet())
            assertNull(last)

            chat.cancelScheduledRead(caller.id, first.id)
            assertEquals(listOf(second.id), chat.listScheduledReads(caller.id, 10, 0).first.map { it.id })
            chat.promoteScheduledRead(second.id, due + 1)
            assertTrue(chat.listScheduledReads(caller.id, 10, 0).first.isEmpty())
        }
    }

    @Test fun aDailyReadCreatesOneOccurrenceAcrossRepeatedDeliveryAndStopsAfterCancellation() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(null, "QA daily schedule")
            val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val first = Instant.parse("2035-07-18T22:40:00Z").toEpochMilli()
            val later = Instant.parse("2035-07-21T04:40:00Z").toEpochMilli()
            val next = Instant.parse("2035-07-21T22:40:00Z").toEpochMilli()
            val series = chat.scheduleRead(owner.id, "Daily clock", "Read the device time",
                first, ScheduledReadPolicy.CLOCK_TOOL, true, DailyReadSchedule("07:40", "Asia/Seoul"))

            assertTrue(chat.promoteDailyScheduledRead(series.id, first, first - 1).early)
            val one = chat.promoteDailyScheduledRead(series.id, first, later)
            val two = chat.promoteDailyScheduledRead(series.id, first, later + 1)
            assertEquals(one, two)
            assertEquals(next, one.nextDueAt)
            val occurrence = checkNotNull(one.occurrenceId)
            assertEquals(occurrence, ScheduledReadPolicy.occurrenceId(series.id, first))
            assertEquals(listOf(occurrence), chat.queuedRuns().map { it.id })
            assertEquals(setOf(occurrence to 0L, series.id to next), chat.pendingScheduledReadWakeups().toSet())
            assertEquals(listOf(series.id), chat.listScheduledReads(owner.id, 10, 0).first.map { it.id })
            val following = Instant.parse("2035-07-22T22:40:00Z").toEpochMilli()
            val whileQueued = chat.promoteDailyScheduledRead(series.id, next, next)
            assertEquals(occurrence, whileQueued.occurrenceId)
            assertEquals(following, whileQueued.nextDueAt)
            assertEquals(listOf(occurrence), chat.queuedRuns().map { it.id })
            assertEquals(setOf(occurrence to 0L, series.id to following), chat.pendingScheduledReadWakeups().toSet())
            chat.startRun(occurrence)
            chat.verifyScheduledRead(occurrence, room.id)

            val stopped = chat.cancelScheduledRead(owner.id, series.id)
            assertEquals("cancelled", stopped.registration.status)
            assertEquals(occurrence, stopped.occurrence?.id)
            assertEquals(ScheduledReadPolicy.STOP_REQUESTED, stopped.occurrence?.errorCode)
            assertNull(chat.promoteDailyScheduledRead(series.id, following, following).occurrenceId)
            assertTrue(chat.pendingScheduledReadWakeups().none { it.first == series.id })
            assertTrue(runCatching { chat.verifyScheduledRead(occurrence, room.id) }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { chat.writeRunAnswer(occurrence, "late answer") }.exceptionOrNull() is CancellationException)
        }
    }

    @Test fun cancellingADailyReadAlsoCancelsItsQueuedOccurrence() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(null, "QA queued recurrence")
            val caller = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val due = Instant.parse("2035-08-01T07:40:00Z").toEpochMilli()
            val series = chat.scheduleRead(caller.id, "Daily clock", "Read device time",
                due, ScheduledReadPolicy.CLOCK_TOOL, true, DailyReadSchedule("07:40", "UTC"))
            val occurrence = checkNotNull(chat.promoteDailyScheduledRead(series.id, due, due).occurrenceId)
            val first = chat.cancelScheduledRead(caller.id, series.id)
            val repeat = chat.cancelScheduledRead(caller.id, series.id)
            assertEquals(first, repeat)
            assertEquals("cancelled", first.registration.status)
            assertEquals(occurrence, first.occurrence?.id)
            assertEquals("cancelled", first.occurrence?.status)
            assertTrue(chat.queuedRuns().isEmpty())
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
            assertNull(chat.assistantForRun(occurrence))
        }
    }

    @Test fun dailyClockRunsThroughWorkManagerAndArmsTheNextDay() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = (context.applicationContext as LocalAgentApplication).container
        val chat = app.repository.chat
        val system = WorkManager.getInstance(context)
        val project = chat.createProject("QA daily clock ${UUID.randomUUID()}",
            ProjectSettings(memoryMode = "off", useOwnerMemory = false, learnOwnerFacts = false))
        val room = chat.createThread(project.id, "QA daily clock")
        val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
        val due = System.currentTimeMillis() + 10_000
        val first = Instant.ofEpochMilli(due).atOffset(ZoneOffset.UTC)
        val daily = DailyReadSchedule(first.toLocalTime().toString(), "UTC")
        val create = ToolCall(UUID.randomUUID().toString(), ScheduledReadToolCatalog.CREATE, buildJsonObject {
            put("title", "Daily clock fixture")
            put("prompt", "Read the device time")
            put("datetime", first.toString())
            put("readTool", ScheduledReadPolicy.CLOCK_TOOL)
            put(ScheduledReadToolCatalog.DAILY_ZONE, daily.zoneId)
            put(ScheduledReadToolCatalog.CLOCK_RECEIPT_ONLY, true)
        })
        var scheduleId: String? = null
        try {
            val receipt = app.scheduledReads.execute(create, owner.id)
            val id = Json.parseToJsonElement(receipt.content).jsonObject.getValue("scheduleId").jsonPrimitive.content
            scheduleId = id
            assertEquals(VerificationState.VERIFIED, receipt.verification)
            val nextDue = daily.nextAfter(due)
            val occurrence = ScheduledReadPolicy.occurrenceId(id, due)
            val work = withTimeout(90_000L) {
                system.getWorkInfosForUniqueWorkFlow("$id-at-$due").first { items ->
                    items.any { it.state.isFinished }
                }.single()
            }
            assertEquals(WorkInfo.State.SUCCEEDED, work.state)
            assertEquals("completed", chat.run(occurrence)?.status)
            assertNotNull(chat.assistantForRun(occurrence))
            val saved = checkNotNull(chat.run(id))
            assertEquals(nextDue, Json.decodeFromString<ScheduledReadRequest>(saved.contextJson).atEpochMillis)
            val next = system.getWorkInfosForUniqueWork("$id-at-$nextDue").get(5, TimeUnit.SECONDS).single()
            assertEquals(WorkInfo.State.ENQUEUED, next.state)
            assertEquals(NetworkType.NOT_REQUIRED, next.constraints.requiredNetworkType)
        } finally {
            withContext(NonCancellable) {
                try {
                    scheduleId?.let { id ->
                        val cancel = ToolCall(UUID.randomUUID().toString(), ScheduledReadToolCatalog.CANCEL,
                            buildJsonObject { put("scheduleId", id) })
                        app.scheduledReads.execute(cancel, owner.id)
                    }
                } finally {
                    chat.updateRun(owner.id, "completed")
                    chat.deleteProject(project.id)
                }
            }
        }
    }

    @Test fun futureGmailOccurrenceRequiresNetworkAndRearmsWithoutDuplication() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = (context.applicationContext as LocalAgentApplication).container
        val chat = app.repository.chat
        val system = WorkManager.getInstance(context)
        val project = chat.createProject("QA Gmail network ${UUID.randomUUID()}",
            ProjectSettings(memoryMode = "off", useOwnerMemory = false, learnOwnerFacts = false))
        try {
            val room = chat.createThread(project.id, "QA Gmail network")
            val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val due = Instant.now().plusSeconds(3_600).toEpochMilli()
            val first = Instant.ofEpochMilli(due).atOffset(ZoneOffset.UTC)
            val binding = ScheduledGmailBinding("newer_than:1d subject:fixture", "a".repeat(64), 1)
            val plan = chat.scheduleRead(owner.id, "Gmail network fixture", "Collect headlines", due,
                ScheduledReadPolicy.GMAIL_TOOL,
                daily = DailyReadSchedule(first.toLocalTime().toString(), "UTC"), gmail = binding)
            val workName = "${plan.id}-at-$due"
            try {
                app.scheduledReads.rearm(plan.id, due)
                val original = system.getWorkInfosForUniqueWork(workName).get(5, TimeUnit.SECONDS).single()
                assertEquals(WorkInfo.State.ENQUEUED, original.state)
                assertEquals(NetworkType.CONNECTED, original.constraints.requiredNetworkType)

                app.scheduledReads.rearm(plan.id, due)
                val restored = system.getWorkInfosForUniqueWork(workName).get(5, TimeUnit.SECONDS).single()
                assertEquals(original.id, restored.id)
                assertEquals(0, restored.runAttemptCount)
                assertNull(chat.run(ScheduledReadPolicy.occurrenceId(plan.id, due)))
            } finally {
                withContext(NonCancellable) {
                    val cancel = ToolCall(UUID.randomUUID().toString(), ScheduledReadToolCatalog.CANCEL,
                        buildJsonObject { put("scheduleId", plan.id) })
                    app.scheduledReads.execute(cancel, owner.id)
                }
            }
            assertEquals("cancelled", chat.run(plan.id)?.status)
            assertEquals(WorkInfo.State.CANCELLED,
                system.getWorkInfosForUniqueWork(workName).get(5, TimeUnit.SECONDS).single().state)
        } finally {
            withContext(NonCancellable) { chat.deleteProject(project.id) }
        }
    }

    @Test fun scheduledGmailKeepsItsExactApprovalAndDropsOutputAfterAccountChange() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(null, "QA Gmail schedule")
            val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val due = Instant.parse("2035-07-18T22:40:00Z").toEpochMilli()
            val binding = ScheduledGmailBinding("newer_than:1d subject:market", "a".repeat(64), 3)
            val plan = chat.scheduleRead(owner.id, "Market brief", "Collect headlines", due,
                ScheduledReadPolicy.GMAIL_TOOL, daily=DailyReadSchedule("07:40", "Asia/Seoul"), gmail=binding)
            val occurrence = checkNotNull(chat.promoteDailyScheduledRead(plan.id, due, due).occurrenceId)
            val row = chat.startRun(occurrence)
            assertEquals(binding, QueuedChatRequest.fromJson(row.contextJson).scheduledGmail)
            assertFalse(chat.finishScheduledGmail(occurrence, room.id, "private headline", "Reconnect Gmail") { false })
            assertEquals("paused", chat.run(occurrence)?.status)
            assertEquals("Gmail 연결 확인 필요", chat.assistantForRun(occurrence)?.text)

            val following = due + 86_400_000
            assertEquals("paused", chat.run(plan.id)?.status)
            assertEquals(ScheduledReadPolicy.GMAIL_SERIES_RECONNECT, chat.run(plan.id)?.errorCode)
            assertNull(chat.promoteDailyScheduledRead(plan.id, following, following).occurrenceId)
            assertTrue(chat.pendingScheduledReadWakeups().isEmpty())
            assertTrue(chat.listScheduledReads(owner.id, 10, 0).first.single().needsGmailReconnect)
            assertEquals("cancelled", chat.cancelScheduledRead(owner.id, plan.id).registration.status)

            val approvedAgain = chat.scheduleRead(owner.id, "Market brief", "Collect headlines", following,
                ScheduledReadPolicy.GMAIL_TOOL, daily=DailyReadSchedule("07:40", "Asia/Seoul"), gmail=binding.copy(generation=4))
            val next = checkNotNull(chat.promoteDailyScheduledRead(approvedAgain.id, following, following).occurrenceId)
            val started = chat.startRun(next)
            val reservedAnswer = checkNotNull(chat.assistantForRun(next))
            assertEquals("", chat.fullMessageText(reservedAnswer.id))
            val recovered = checkNotNull(chat.recoverOrphanedRun(started))
            assertEquals("queued", recovered.status)
            assertEquals(started.userMessageId, recovered.userMessageId)
            assertEquals(started.contextJson, recovered.contextJson)
            assertEquals(listOf(next), chat.pendingScheduledReadWakeups().map { it.first }.filter { it == next })
            assertEquals(next, chat.promoteDailyScheduledRead(approvedAgain.id, following, following).occurrenceId)
            chat.startRun(next)
            assertTrue(chat.finishScheduledGmail(next, room.id, "Verified headline", "Reconnect Gmail") { true })
            assertEquals("completed", chat.run(next)?.status)
            assertEquals(reservedAnswer.id, chat.assistantForRun(next)?.id)
            assertEquals("Verified headline", chat.assistantForRun(next)?.text)
            assertTrue(runCatching {
                chat.finishScheduledGmail(next, room.id, "Duplicate headline", "Reconnect Gmail") { true }
            }.isFailure)
            assertEquals("Verified headline", chat.assistantForRun(next)?.text)
        }
    }

    @Test fun overdueGmailMovesToTodayAndTwoDailyBriefsSurviveAnInterruptedRun() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(null, "QA Gmail daily continuity")
            val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val missed = Instant.parse("2035-07-18T22:40:00Z").toEpochMilli()
            val today = Instant.parse("2035-07-21T22:40:00Z").toEpochMilli()
            val tomorrow = Instant.parse("2035-07-22T22:40:00Z").toEpochMilli()
            val binding = ScheduledGmailBinding("newer_than:1d subject:fixture", "a".repeat(64), 3)
            val plan = chat.scheduleRead(owner.id, "Daily headlines", "Read synthetic headlines", missed,
                ScheduledReadPolicy.GMAIL_TOOL, daily = DailyReadSchedule("07:40", "Asia/Seoul"), gmail = binding)
            val beforeToday = today - 5 * 60_000
            val catchup = chat.promoteDailyScheduledRead(plan.id, missed, beforeToday)
            assertNull(catchup.occurrenceId)
            assertEquals(today, catchup.nextDueAt)
            assertEquals(catchup, chat.promoteDailyScheduledRead(plan.id, missed, beforeToday + 1))
            assertNull(chat.run(ScheduledReadPolicy.occurrenceId(plan.id, missed)))
            assertTrue(chat.promoteDailyScheduledRead(plan.id, today, beforeToday).early)

            suspend fun start(due: Long): String {
                val dispatch = chat.promoteDailyScheduledRead(plan.id, due, due + 10_000)
                val id = checkNotNull(dispatch.occurrenceId)
                assertEquals(ScheduledReadPolicy.occurrenceId(plan.id, due), id)
                assertEquals(id, chat.promoteDailyScheduledRead(plan.id, due, due + 12_000).occurrenceId)
                val row = chat.startRun(id)
                val request = QueuedChatRequest.fromJson(row.contextJson)
                assertEquals(binding, request.scheduledGmail)
                assertEquals(due, request.scheduledReadOccurrenceAt)
                return id
            }

            val first = start(today)
            val firstAnswer = checkNotNull(chat.assistantForRun(first))
            assertTrue(chat.finishScheduledGmail(first, room.id, "First fixture headline", "Reconnect Gmail") { true })
            val second = start(tomorrow)
            val blank = checkNotNull(chat.assistantForRun(second))
            val interrupted = checkNotNull(chat.run(second))
            assertEquals("", blank.text)
            assertEquals("queued", chat.recoverOrphanedRun(interrupted)?.status)
            assertEquals(listOf(second), chat.queuedRuns().map { it.id })
            assertEquals(second, chat.promoteDailyScheduledRead(plan.id, tomorrow, tomorrow + 15_000).occurrenceId)
            chat.startRun(second)
            assertTrue(chat.finishScheduledGmail(second, room.id, "Second fixture headline", "Reconnect Gmail") { true })
            assertEquals(firstAnswer.id, chat.assistantForRun(first)?.id)
            assertEquals("First fixture headline", chat.assistantForRun(first)?.text)
            assertEquals(blank.id, chat.assistantForRun(second)?.id)
            assertEquals("Second fixture headline", chat.assistantForRun(second)?.text)
            assertTrue(chat.queuedRuns().isEmpty())
            assertEquals(2, chat.runsForThread(room.id).count { it.status=="completed" && ScheduledReadPolicy.isId(it.id) })
        }
    }

    @Test fun gmailTransientRetrySurvivesRestartWithoutDuplicatingOccurrenceOrReply() = runBlocking(Dispatchers.IO) {
        isolated { chat ->
            val room = chat.createThread(null, "QA Gmail retry continuity")
            val owner = chat.startRun(chat.createRun(room.id, room.activeBranchId).id)
            val due = Instant.parse("2035-07-18T22:40:00Z").toEpochMilli()
            val binding = ScheduledGmailBinding("subject:fixture", "a".repeat(64), 3)
            val plan = chat.scheduleRead(owner.id, "Daily headlines", "Read synthetic headlines", due,
                ScheduledReadPolicy.GMAIL_TOOL, daily = DailyReadSchedule("07:40", "Asia/Seoul"), gmail = binding)
            val dispatch = chat.promoteDailyScheduledRead(plan.id, due, due)
            val id = checkNotNull(dispatch.occurrenceId)
            chat.startRun(id)
            val replyId = checkNotNull(chat.assistantForRun(id)).id
            assertNull(chat.scheduledGmailRetry(id, room.id))
            assertNull(chat.deferScheduledGmailRetry(id, room.id, due + ScheduledReadPolicy.GMAIL_RETRY_WINDOW_MS))
            val first = checkNotNull(chat.deferScheduledGmailRetry(id, room.id, due))
            assertEquals(1, first.attempt)
            assertEquals(due + 15_000L, first.notBefore)
            assertEquals(first, chat.deferScheduledGmailRetry(id, room.id, due + 1))

            assertEquals("queued", chat.recoverOrphanedRun(checkNotNull(chat.run(id)))?.status)
            assertEquals(listOf(id), chat.queuedRuns().map { it.id })
            chat.startRun(id)
            assertEquals(first, chat.scheduledGmailRetry(id, room.id))
            val second = checkNotNull(chat.deferScheduledGmailRetry(id, room.id, first.notBefore))
            assertEquals(2, second.attempt)
            assertEquals(due + 75_000L, second.notBefore)
            assertNull(chat.deferScheduledGmailRetry(id, room.id, second.notBefore))

            assertTrue(chat.finishScheduledGmail(id, room.id, "Fixture headline", "Reconnect Gmail") { true })
            assertEquals(replyId, chat.assistantForRun(id)?.id)
            assertEquals("Fixture headline", chat.assistantForRun(id)?.text)
            assertEquals(1, chat.runsForThread(room.id).count { it.id == id && it.status == "completed" })
            assertTrue(chat.queuedRuns().isEmpty())

            val tomorrow = Instant.parse("2035-07-19T22:40:00Z").toEpochMilli()
            val nextId = checkNotNull(chat.promoteDailyScheduledRead(plan.id, tomorrow, tomorrow).occurrenceId)
            chat.startRun(nextId)
            val pending = checkNotNull(chat.deferScheduledGmailRetry(nextId, room.id, tomorrow))
            chat.cancelScheduledRead(owner.id, plan.id)
            assertTrue(runCatching {
                chat.deferScheduledGmailRetry(nextId, room.id, pending.notBefore)
            }.exceptionOrNull() is CancellationException)
            assertEquals("", chat.assistantForRun(nextId)?.text)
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
