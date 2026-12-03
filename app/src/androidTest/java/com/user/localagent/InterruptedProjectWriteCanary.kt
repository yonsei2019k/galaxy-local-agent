package com.user.localagent

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.user.localagent.compute.PcComputeSettings
import com.user.localagent.core.*
import com.user.localagent.data.ProjectSettings
import com.user.localagent.engine.RustExecutionJournal
import com.user.localagent.externalagent.ExternalAgentSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Simulates losing the provider result just after an isolated write commits. Recovery and the successor are real. */
@RunWith(AndroidJUnit4::class)
class InterruptedProjectWriteCanary {
    @Test fun recoversTheCommittedWriteWithoutAnotherDispatch() = verifyRecovery(replaced=false)

    @Test fun doesNotRepeatTheWriteIfTheFileWasReplaced() = verifyRecovery(replaced=true)

    private fun verifyRecovery(replaced:Boolean) = runBlocking(Dispatchers.IO) {
        val test=InstrumentationRegistry.getInstrumentation()
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("interruptedProjectWriteApproved")=="true")
        val context=test.targetContext
        check(context.packageManager.getPackageInfo(context.packageName,0).longVersionCode==args.getString("expectedVersion")?.toLongOrNull())
        val app=(context.applicationContext as LocalAgentApplication).container
        val coordinator=app.scopedRuns
        val chat=app.repository.chat
        check(!coordinator.hasActiveRuns.value && !coordinator.busy.value && chat.queuedRuns().isEmpty() && !app.imageStudio.state.value.running)
        val model=ExternalAgentSettings.MODEL_ID
        val authority=ExternalAgentSettings.get(context,model).capture()
        check(authority.enabled && authority.allowsPersonalData && PcComputeSettings.get(context).snapshot()!=null)
        val pcRevision=PcComputeSettings.get(context).captureTextAuthority().revision
        val tag="qa-interrupted-write-"+UUID.randomUUID()
        val allowed=setOf("read_project_file","write_project_file",GoalToolCatalog.GET,GoalProgressToolCatalog.READ,GoalProgressToolCatalog.VERIFY)
        val settings=ProjectSettings(modelId=model,useOwnerMemory=false,learnOwnerFacts=false,disabledTools=ToolRegistry.definitions.keys-allowed)
        val project=chat.createProject(tag,settings)
        val room=chat.createThread(project.id,tag)
        val workspace=app.workspaceFor(project.id)
        val access=chat.accessScope(room.id)
        val path="result.txt"
        val secret="RECOVER-"+UUID.randomUUID().toString().replace("-","").uppercase().take(18)
        val currentContent=if(replaced)"Existing content added after the observed dispatch: "+secret else secret
        fun status(value:String)=test.sendStatus(2,Bundle().apply {putString("writeRecoveryStage",value)})
        try {
            check(!workspace.state.value.external && workspace.list().isEmpty())
            val text="현재 프로젝트에 result.txt를 저장하고 실제로 다시 읽은 확인 코드를 알려 주세요. 저장이 이미 확인됐다면 다시 쓰지 마세요. 이미 다시 읽은 파일 내용이 전달되면 그 내용으로 답하고 다시 읽지 마세요. 저장 완료 조건은 실제 저장 근거를 목표에 연결해 확인해 주세요."
            val user=chat.addMessage(room.id,room.activeBranchId,"user",text)
            val parent=chat.createRun(room.id,room.activeBranchId,user.id,model)
            val writeTarget=GoalProofTarget(GoalProofKind.PROJECT_FILE,path)
            val readTarget=GoalProofTarget(GoalProofKind.PROJECT_FILE_READ,path)
            val goal=coordinator.goals.saveGuarded(access,GoalDefinition(threadId=room.id,projectId=project.id,outcome=text,
                criteria=listOf(GoalCriterion(text=writeTarget.projectFileCriterion(),proofTarget=writeTarget),
                    GoalCriterion(text=readTarget.projectFileReadCriterion(),proofTarget=readTarget)),
                status=GoalStatus.PAUSED,linkedRunIds=listOf(parent.id)))
            val segment=GoalSegmentBinding(goal.id,goal.updatedAt,goalWorkDigest(goal),access.scopeKey,access.threadRevision,
                access.useOwnerMemory,access.memoryEnabled,parent.id,null,null,1,System.currentTimeMillis(),0,0)
            val request=QueuedChatRequest(parent.id,room.id,room.activeBranchId,project.id,text,model,false,emptyList(),user.id,
                workspaceBinding=workspace.bindingFingerprint(),goal=goal,goalSegment=segment,capturedPcRevision=pcRevision,
                allowExternalAgent=true,externalAgentRevision=authority.revision)
            val call=ToolCall("qa-write", "write_project_file",buildJsonObject {put("path",path);put("content",secret)})
            val intended=checkNotNull(GoalFileReadback.intended(call))
            chat.updateRunContext(parent.id,request.toJson())
            chat.startRun(parent.id)
            val binding=goalJournalBinding(request,access.scopeKey)
            val checkpoint=RustExecutionJournal(binding.toString(),localGoalJournalProfile(request)).use {journal->
                journal.begin(binding.toString(),call)
                Json.parseToJsonElement(journal.checkpoint())
            }
            val active=Json.parseToJsonElement(request.toJson()).jsonObject
            chat.updateRunContext(parent.id,JsonObject(active+("sharedEngineState" to checkpoint)).toString())
            chat.recordDispatchedGoalFile(parent.id,InterruptedGoalFileCheck.marker(call,intended,0),binding)
            workspace.write(path,currentContent)
            chat.updateRun(parent.id,"interrupted",errorCode="process_restarted")
            status("file_written_and_receipt_not_recorded")

            coordinator.recoverVisibleGoal(parent.id,room.id)
            if(replaced) {
                withTimeout(30_000) {
                    while(chat.run(parent.id)?.errorCode!=GoalAutopilotPauseReason.FILE_READBACK_MISMATCH.code)delay(250)
                }
                val recorded=checkNotNull(chat.run(parent.id))
                check(recorded.status=="interrupted" && goalRunEffectsUnresolved(recorded,access.scopeKey))
                val recovered=QueuedChatRequest.fromJson(recorded.contextJson)
                check(recovered.previousSteps.isEmpty() && recovered.readbackObligations==null)
                val live=checkNotNull(coordinator.goals.loadGuarded(access))
                check(live.status==GoalStatus.PAUSED && live.linkedRunIds==listOf(parent.id))
                check(chat.runsForThread(room.id).single()==recorded)
                check(app.repository.forThread(room.id).toolRunEvidence(InterruptedGoalFileCheck.auditId(parent.id,call.id))==null)
                check(coordinator.pendingActions.value.none {it.threadId==room.id})
                check(workspace.read(path)==currentContent)
                status("replacement_preserved_no_replay_or_false_completion")
                workspace.write(path,secret,com.user.localagent.workspace.ProjectWorkspace.sha256(currentContent))
                coordinator.recoverVisibleGoal(parent.id,room.id)
                status("owner_restored_expected_file_for_recheck")
            }
            withTimeout(100_000) {
                while(true) {
                    val row=checkNotNull(chat.run(parent.id))
                    if(replaced && row.errorCode==GoalAutopilotPauseReason.FILE_READBACK_MISMATCH.code)
                        coordinator.recoverVisibleGoal(parent.id,room.id)
                    val saved=QueuedChatRequest.fromJson(row.contextJson)
                    val step=saved.previousSteps.singleOrNull()
                    if(step?.evidence?.state==VerificationState.VERIFIED) {
                        check(step.tool==call.name && step.arguments==call.arguments)
                        check(!goalRunEffectsUnresolved(row,access.scopeKey))
                        val evidence=checkNotNull(app.repository.forThread(room.id).toolRunEvidence(checkNotNull(step.evidence.auditId)))
                        check(evidence.runId==parent.id && evidence.threadId==room.id && evidence.success && evidence.name==call.name)
                        check(goalCriterionMatches(goal.criteria.first(),step))
                        status("same_file_recovered_and_audited")
                        break
                    }
                    delay(250)
                }
            }

            var lastProgress=""
            withTimeout(180_000) {
                while(true) {
                    val live=checkNotNull(coordinator.goals.loadGuarded(access))
                    check(live.linkedRunIds.size<=3)
                    val tip=checkNotNull(chat.run(live.linkedRunIds.last()))
                    val reason=tip.errorCode.orEmpty().takeIf {it.matches(Regex("[A-Za-z0-9_]{1,80}"))}.orEmpty()
                    val progress="goal_"+live.status.name+"_segments_"+live.linkedRunIds.size+"_tip_"+tip.status+"_reason_"+reason
                    if(progress!=lastProgress){status(progress);lastProgress=progress}
                    if(tip.id!=parent.id) {
                        val child=requireGoalRunBinding(live,tip)
                        requireSameGoalAuthority(request,child)
                        val followupSteps=live.linkedRunIds.drop(1).flatMap {runId->
                            val followup=requireGoalRunBinding(live,checkNotNull(chat.run(runId)))
                            followup.previousSteps.drop(followup.goalReadbackSeedCount)
                        }
                        check(followupSteps.none {it.tool=="write_project_file"}) {"The write was dispatched again"}
                        check(coordinator.pendingActions.value.none {it.threadId==room.id&&it.call.name=="write_project_file"}) {
                            "Recovery requested another write approval"
                        }
                        if(live.status==GoalStatus.COMPLETE) {
                            check(tip.status=="completed")
                            check(followupSteps.count {it.tool=="read_project_file" && it.evidence.state==VerificationState.VERIFIED}==1)
                            check(goalCompletionProofsMatch(child,live))
                            check(secret in chat.assistantForRun(tip.id)?.text.orEmpty())
                            break
                        }
                        check(tip.status !in setOf("failed","interrupted","cancelled","paused")) {
                            "Successor stopped: "+tip.errorCode
                        }
                    }
                    delay(300)
                }
            }
            check(workspace.read(path)==secret)
            status("one_write_then_verified_reply_and_goal_completion")
        } finally {
            withContext(NonCancellable) {
                val current=checkNotNull(chat.project(project.id))
                check(current.title==tag && current.workspaceKey==project.id && current.settings==settings)
                check(chat.threads.first().filter {it.projectId==project.id}.map {it.id}==listOf(room.id))
                coordinator.goalMutation.withLock {
                    coordinator.goals.loadGuarded(access)?.let {goal ->
                        if(goal.status!=GoalStatus.COMPLETE)coordinator.goals.saveGuarded(access,goal.copy(status=GoalStatus.PAUSED))
                    }
                }
                withContext(Dispatchers.Main.immediate) {coordinator.stopThreadWork(room.id)}
                withTimeout(30_000) {
                    while(chat.runsForThread(room.id).any {it.status in setOf("queued","running","waiting_approval")||
                        com.user.localagent.voice.RunKeepAlive.snapshot(it.id).active}||
                        withContext(Dispatchers.Main.immediate){coordinator.executionForThread(room.id)!=null})delay(100)
                }
                coordinator.goalMutation.withLock {
                    check(!workspace.state.value.external && workspace.list().all {it.path==path&&!it.directory})
                    workspace.discard()
                    chat.deleteProject(project.id,true)
                    check(chat.project(project.id)==null)
                }
                status("qa_project_removed")
            }
        }
    }
}
