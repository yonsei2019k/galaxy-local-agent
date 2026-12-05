package com.user.localagent

import com.user.localagent.core.*
import com.user.localagent.data.ChatRunRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic restart checkpoints. No process, service, model or device is involved. */
class GoalRestartRecoveryTest {
    private val goal=GoalDefinition("goal-r","thread","project","Verify the requested restart QA result",
        listOf(GoalCriterion("criterion","Actual result is verified")),status=GoalStatus.ACTIVE,linkedRunIds=listOf("run-r"),updatedAt=20)
    private val started=1_000_000L
    private val segment=GoalSegmentBinding(goal.id,10,goalWorkDigest(goal),"scope",4,false,true,"run-r",null,null,1,started,0,0)
    private val request=QueuedChatRequest("run-r","thread","branch","project","Restart QA request","local-model",false,emptyList(),"user-r",
        workspaceBinding="workspace",goal=goal,goalSegment=segment)
    private val call=ToolCall("call-1","search_notes",buildJsonObject {put("query","QA")})
    private val read=ToolResult(call.id,true,"Synthetic note list",VerificationState.VERIFIED,"Synthetic exact host result")
    private val step=HarnessStep(call,StepEvidence(call.name,VerificationState.VERIFIED,read.verificationSummary))

    /** finish=false leaves the call in flight, as at a process death during the effect. */
    private fun checkpoint(finish:Boolean=true,seal:Boolean=false,another:ToolCall?=null,first:ToolCall=call):String = runBlocking {
        var stored:String?=null
        val effects=GoalEffectRecorder(FakeGoalExecutionJournal(goalJournalBinding(request,"scope").toString()),{goalJournalBinding(request,"scope").toString()},{stored=it})
        check(effects.begin(first));if(finish)effects.finish(read)
        if(another!=null)check(effects.begin(another))
        if(seal)stored=effects.sealCheckpoint()
        checkNotNull(stored)
    }
    private fun row(native:String?,status:String="interrupted",errorCode:String?="process_restarted"):ChatRunRecord {
        val captured=JsonObject(Json.parseToJsonElement(request.copy(previousSteps=listOf(step)).toJson()).jsonObject+("goalActiveMs" to JsonPrimitive(100)))
        val context=native?.let {JsonObject(captured+("sharedEngineState" to Json.parseToJsonElement(it)))}?:captured
        return ChatRunRecord(id=request.runId,threadId=request.threadId,branchId=request.branchId,userMessageId=request.userMessageId,
            projectId=request.projectId,modelId=request.modelId,thinking=request.thinking,status=status,contextJson=context.toString(),errorCode=errorCode)
    }
    private fun decide(row:ChatRunRecord)=goalSegmentDecision(row,goal,"scope",started+100,goalRunEffectsUnresolved(row,"scope"))
    private fun restart(row:ChatRunRecord)=goalRestartDecision(row,goal,"scope",started+100,goalRunEffectsUnresolved(row,"scope"))

    @Test fun admittedGoalCanResumeBeforeFirstDispatchButLegacyMissingEvidenceCannot() {
        val queued=row(null,status="queued",errorCode=null).copy(contextJson=request.toJson())
        val interrupted=queued.copy(status="interrupted",startedAt=started,finishedAt=started+20,errorCode="process_restarted",
            contextJson=recordGoalAdmission(queued))
        assertTrue(restart(interrupted) is GoalSegmentDecision.Continue)
        assertTrue(goalRunEffectsUnresolved(interrupted,"different-scope"))
        assertTrue(goalRunEffectsUnresolved(interrupted.copy(contextJson=request.toJson()),"scope"))
        val evidence=Json.parseToJsonElement(interrupted.contextJson).jsonObject
        val write=ToolCall("write-first","save_note",buildJsonObject {put("title","Fixture");put("content","Fixture")})
        val inFlight=JsonObject(evidence+("sharedEngineState" to Json.parseToJsonElement(checkpoint(finish=false,first=write))))
        assertTrue(goalRunEffectsUnresolved(interrupted.copy(contextJson=inFlight.toString()),"scope"))
    }

    @Test fun savedLocalApprovalCanBeRestoredOnlyBeforeDispatchAndWithoutOwnerStop()=runBlocking {
        val empty=FakeGoalExecutionJournal(goalJournalBinding(request,"scope").toString()).use {it.checkpoint()}
        val candidate=GoalSavedApproval(call,"Review exact synthetic action")
        val original=Json.parseToJsonElement(row(empty,status="running",errorCode=null).contextJson).jsonObject
        val context=JsonObject(original+mapOf(
            GOAL_SAVED_APPROVAL to candidate.json(),
            "localGoalJournal" to buildJsonObject {
                put("scopeKey","scope");put("pending",true);put("uncertain",false)
            }))
        val waiting=row(empty,status="running",errorCode=null).copy(contextJson=context.toString())
        assertEquals(call.arguments,GoalSavedApproval.read(context)?.call?.arguments)
        assertTrue(goalApprovalCanPark(waiting))
        assertFalse(goalRunEffectsUnresolved(waiting.copy(status="paused",errorCode=GOAL_OWNER_INPUT),"scope"))
        assertFalse(goalApprovalCanPark(waiting.copy(errorCode=GOAL_STOP_REQUESTED)))
        assertFalse(goalApprovalCanPark(waiting.copy(contextJson=JsonObject(context+
            ("sharedEngineState" to Json.parseToJsonElement(checkpoint(finish=false)))).toString())))
    }

    @Test fun aClaimedApprovalCanBeParkedAfterItsExactNoEffectReceipt() {
        val write=ToolCall("call-file","write_project_file",buildJsonObject {put("path","x.txt");put("content","synthetic")})
        val bound=goalJournalBinding(request,"scope").toString()
        val journal=FakeGoalExecutionJournal(bound)
        journal.begin(bound,write)
        val saving=GoalSavedApproval(write,"Synthetic preview").json()
        fun withApproval(checkpoint:String,approval:JsonObject):ChatRunRecord {
            val parent=row(checkpoint,status="running",errorCode=null)
            val context=Json.parseToJsonElement(parent.contextJson).jsonObject
            return parent.copy(contextJson=JsonObject(context+(GOAL_SAVED_APPROVAL to approval)).toString())
        }
        assertFalse(goalApprovalCanPark(withApproval(journal.checkpoint(),saving)))
        journal.outcome(write,ToolResult(write.id,false,"",VerificationState.FAILED,effectNotApplied=true))
        val settled=journal.sealCheckpoint()
        assertTrue(goalApprovalCanPark(withApproval(settled,saving)))
        assertFalse(goalApprovalCanPark(withApproval(settled,GoalSavedApproval(write.copy(id="different"),null).json())))
    }

    @Test fun aRestartedParentWithAResolvedRecordIsAContinuableCheckpoint() {
        val parent=row(checkpoint())
        assertFalse(goalRunEffectsUnresolved(parent,"scope"))
        assertFalse(goalSourceNativeEffectsUnresolved(parent))
        val next=decide(parent) as GoalSegmentDecision.Continue
        val child=request.copy(runId="run-s",userMessageId="user-s",goal=goal.copy(linkedRunIds=listOf("run-r","run-s")),goalSegment=next.binding,goalLedger=next.ledger)
        requireGoalLaunchBinding(child,child.goal,parent,false,started+200) // Queue and drain re-validate with the same rule.
        assertTrue(restart(parent) is GoalSegmentDecision.Continue)
    }
    @Test fun aRestartedPublicReadCanContinueWithOnlyPreviouslyVerifiedEvidence() {
        val page=ToolCall("public-read","read_webpage",buildJsonObject {put("url","https://example.org/docs")})
        val parent=row(checkpoint(another=page))
        assertFalse(goalRunEffectsUnresolved(parent,"scope"))
        val next=restart(parent) as GoalSegmentDecision.Continue
        assertEquals(listOf("search_notes"),next.ledger.map {it.step.tool})
        assertEquals(1,next.binding.consumedToolCalls)
        val child=request.copy(runId="run-s",userMessageId="user-s",
            goal=goal.copy(linkedRunIds=listOf("run-r","run-s")),goalSegment=next.binding,goalLedger=next.ledger)
        requireGoalLaunchBinding(child,child.goal,parent,false,started+200)
        assertTrue(goalRunEffectsUnresolved(parent,"other-scope"))
        assertTrue(goalRunEffectsUnresolved(parent.copy(errorCode="request_failed_before_finalization"),"scope"))
    }

    @Test fun localPendingReadMustMatchTheNativeJournalAndCannotClearUncertainty() {
        val page=ToolCall("public-read","read_webpage",buildJsonObject {put("url","https://example.org/docs")})
        val parent=row(checkpoint(another=page))
        val context=Json.parseToJsonElement(parent.contextJson).jsonObject
        val local=buildJsonObject {put("scopeKey","scope");put("pending",true);put("uncertain",false)}
        fun withJournal(localJournal:JsonObject, native:JsonElement?)=parent.copy(contextJson=JsonObject(
            (context-"sharedEngineState")+("localGoalJournal" to localJournal)+
                (native?.let {mapOf("sharedEngineState" to it)}?:emptyMap())).toString())
        val native=context.getValue("sharedEngineState").jsonObject
        assertFalse(goalRunEffectsUnresolved(withJournal(local,native),"scope"))
        assertTrue(goalRunEffectsUnresolved(withJournal(local,null),"scope"))
        assertTrue(goalRunEffectsUnresolved(withJournal(local,JsonObject(native+
            ("inFlightTool" to JsonPrimitive("search_notes")))),"scope"))
        assertTrue(goalRunEffectsUnresolved(withJournal(JsonObject(local+("uncertain" to JsonPrimitive(true))),native),"scope"))
    }

    @Test fun aRestartedParentWithAnInFlightWriteStaysAnUnknownEffect() {
        val write=ToolCall("write","save_note",buildJsonObject {put("title","Fixture");put("content","Fixture")})
        val parent=row(checkpoint(another=write))
        assertTrue(goalRunEffectsUnresolved(parent,"scope"))
        assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.UNKNOWN_EFFECT),decide(parent))
        assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.UNKNOWN_EFFECT),restart(parent))
        assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.UNKNOWN_EFFECT),restart(row(null)))
    }
    @Test fun onlyAProcessRestartRelaxesTheClosedRecordRequirement() {
        assertTrue(goalRunEffectsUnresolved(row(checkpoint(),status="completed",errorCode=null),"scope"))
        assertFalse(goalRunEffectsUnresolved(row(checkpoint(seal=true),status="completed",errorCode=null),"scope"))
        assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.UNKNOWN_EFFECT),decide(row(checkpoint(),errorCode="request_failed_before_finalization")))
    }
    @Test fun anOrphanActiveGoalAfterRestartPausesWithADistinctReasonOrContinues() {
        assertTrue(restart(row(checkpoint(seal=true),status="completed",errorCode=null)) is GoalSegmentDecision.Continue)
        assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.PROCESS_RESTARTED),restart(row(checkpoint(seal=true),status="cancelled",errorCode=null)))
        assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.PROCESS_RESTARTED),
            goalRestartDecision(row(checkpoint()),goal.copy(outcome="Changed work"),"scope",started+100,false))
        assertTrue(GoalAutopilotPauseReason.PROCESS_RESTARTED.description.startsWith("앱이 다시 시작되어"))
    }
}
