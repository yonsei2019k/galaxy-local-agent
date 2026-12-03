package com.user.localagent

import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.user.localagent.compute.PcComputeSettings
import com.user.localagent.compute.PcRegistrationOffline
import com.user.localagent.core.*
import com.user.localagent.data.ProjectSettings
import com.user.localagent.engine.RustExecutionJournal
import com.user.localagent.externalagent.ExternalAgentSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Seeds an explicitly synthetic pre-send outage. The timer, successor, PC plan and file read must all be real. */
@RunWith(AndroidJUnit4::class)
class LiveGoalRegisterRecoveryCanary {
    @Test fun scopedOfflineParentResumesThroughRealPcAndReadsTheFixtureOnce() = runBlocking(Dispatchers.IO) {
        val test=InstrumentationRegistry.getInstrumentation()
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveGoalRecoveryApproved")=="true")
        val headless=args.getString("liveGoalRecoveryHeadless")=="true"
        val context=test.targetContext
        val version=context.packageManager.getPackageInfo(context.packageName,0).longVersionCode
        check(version==args.getString("expectedVersion")?.toLongOrNull())
        val app=(context.applicationContext as LocalAgentApplication).container
        val coordinator=app.scopedRuns
        val chat=app.repository.chat
        check(!coordinator.hasActiveRuns.value && !coordinator.busy.value && chat.queuedRuns().isEmpty() && !app.imageStudio.state.value.running)
        val model=ExternalAgentSettings.MODEL_ID
        val authority=ExternalAgentSettings.get(context,model).capture()
        check(authority.enabled && authority.allowsPersonalData && PcComputeSettings.get(context).snapshot()!=null)
        val pcRevision=PcComputeSettings.get(context).captureTextAuthority().revision
        val tag="qa-goal-reconnect-"+UUID.randomUUID()
        val file="fixture.txt"
        val secret="CHECK-"+UUID.randomUUID().toString().replace("-","").uppercase().take(18)
        val allowed=setOf("read_project_file",GoalToolCatalog.GET,GoalProgressToolCatalog.READ,GoalProgressToolCatalog.VERIFY)
        val settings=ProjectSettings(modelId=model,useOwnerMemory=false,learnOwnerFacts=false,disabledTools=ToolRegistry.definitions.keys-allowed)
        val project=chat.createProject(tag,settings)
        val room=chat.createThread(project.id,tag)
        val workspace=app.workspaceFor(project.id)
        val access=chat.accessScope(room.id)
        fun status(stage:String)=test.sendStatus(2,Bundle().apply {putString("goalReconnectStage",stage)})
        var waitId:String?=null
        try {
            check(!workspace.state.value.external && workspace.list().isEmpty())
            workspace.write(file,secret)
            val proof=GoalProofTarget(GoalProofKind.PROJECT_FILE_READ,file)
            val text="현재 프로젝트에서 fixture.txt 파일을 정확히 한 번 읽고 실제 확인 코드를 답하세요. 파일은 변경하지 마세요. 목표의 파일 읽기 확인은 get_goal과 read_goal_progress에서 확인한 기록을 verify_goal_criterion에 연결해 마쳐 주세요."
            val user=chat.addMessage(room.id,room.activeBranchId,"user",text)
            val parent=chat.createRun(room.id,room.activeBranchId,user.id,model)
            val goal=coordinator.goals.saveGuarded(access,GoalDefinition(threadId=room.id,projectId=project.id,outcome=text,
                criteria=listOf(GoalCriterion(text=proof.projectFileReadCriterion(),proofTarget=proof)),status=GoalStatus.ACTIVE,linkedRunIds=listOf(parent.id)))
            val segment=GoalSegmentBinding(goal.id,goal.updatedAt,goalWorkDigest(goal),access.scopeKey,access.threadRevision,
                access.useOwnerMemory,access.memoryEnabled,parent.id,null,null,1,System.currentTimeMillis(),0,0)
            val request=QueuedChatRequest(parent.id,room.id,room.activeBranchId,project.id,text,model,false,emptyList(),user.id,
                workspaceBinding=workspace.bindingFingerprint(),goal=goal,goalSegment=segment,capturedPcRevision=pcRevision,
                allowExternalAgent=true,externalAgentRevision=authority.revision)
            chat.updateRunContext(parent.id,request.toJson())
            chat.startRun(parent.id)
            val profile=buildJsonObject {
                put("profileId","subscription-codex");put("provider","codex_cli");put("modelId","provider-configured")
                put("reasoning",JsonNull);put("maxToolCalls",18);put("deadlineMs",330_000);put("cloudAuthorized",true)
            }
            val checkpoint=RustExecutionJournal(goalJournalBinding(request,access.scopeKey).toString(),profile.toString()).use {
                Json.parseToJsonElement(it.sealCheckpoint()).jsonObject
            }
            check(checkpoint.getValue("calls").jsonArray.isEmpty())
            val contextJson=JsonObject(Json.parseToJsonElement(request.toJson()).jsonObject+
                mapOf("sharedEngineState" to checkpoint,"goalActiveMs" to JsonPrimitive(1L))).toString()
            val saved=chat.updateRun(parent.id,"paused",CloudStartupFailure(CloudStartupStage.REGISTER,PcRegistrationOffline()).code,contextJson)
            check(goalTransientFailure(saved))
            status("synthetic_offline_checkpoint")

            suspend fun verifyRecovery() {
                coordinator.recoverVisibleGoal(parent.id,room.id)
                val wait=checkNotNull(app.goalWaits.store.get(goal.id))
                waitId=wait.id
                check(wait.matchesTransientParent(saved))
                val work=WorkManager.getInstance(context)
                suspend fun jobs()=withContext(Dispatchers.IO) {
                    work.getWorkInfosForUniqueWork("goal-wait-"+wait.id).get(10,TimeUnit.SECONDS)
                }
                coordinator.recoverVisibleGoal(parent.id,room.id)
                val originalJob=jobs().single().id
                status("one_retry_registered")
                var lastProgress=""
                withTimeout(if(headless)220_000L else 420_000L) {
                    while(true) {
                        val (liveGoal,rows)=coordinator.goalMutation.withLock {
                            checkNotNull(coordinator.goals.loadGuarded(access)) to chat.runsForThread(room.id).associateBy {it.id}
                        }
                        val chain=liveGoal.linkedRunIds
                        check(liveGoal.id==goal.id && chain.firstOrNull()==parent.id && chain.toSet()==rows.keys)
                        var readSource:String?=null
                        var completedRun:String?=null
                        for((index,id) in chain.drop(1).withIndex()) {
                            val row=rows.getValue(id)
                            val child=requireGoalRunBinding(liveGoal,row)
                            requireSameGoalAuthority(request,child)
                            requireGoalSegmentScope(child,access)
                            val part=checkNotNull(child.goalSegment)
                            val prior=rows.getValue(chain[index])
                            check(part.rootRunId==parent.id && part.parentRunId==prior.id &&
                                part.parentCheckpointDigest==goalDigest(prior.contextJson) && part.segmentIndex==index+2) {
                                "Duplicate or disconnected successor in fixture goal"
                            }
                            val fresh=child.previousSteps.drop(child.goalReadbackSeedCount)
                            for(step in fresh) {
                                check(step.tool in allowed)
                                if(step.tool!="read_project_file")continue
                                check(step.arguments["path"]==JsonPrimitive(file))
                                if(step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied) {
                                    check(readSource==null) { "Fixture was read more than once" }
                                    readSource=id
                                } else check(step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied) {
                                    "Uncertain read attempt in fixture goal"
                                }
                            }
                            val stored=readSource!=null && child.goalWorkObservations.any {item->item.jsonObject.let {observed->
                                observed["sourceRunId"]==JsonPrimitive(readSource) && observed["tool"]==JsonPrimitive("read_project_file") &&
                                    observed.getValue("excerpt").jsonPrimitive.content.contains(secret)
                            }}
                            val answered=secret in chat.assistantForRun(id)?.text.orEmpty()
                            if(id==chain.last()) {
                                val code=row.errorCode.orEmpty().takeIf {it.matches(Regex("[A-Za-z0-9_]{1,80}"))}.orEmpty()
                                val progress="segment_"+part.segmentIndex+"_"+row.status+"_code_"+code+"_read_"+(readSource!=null)+"_stored_"+stored+"_answered_"+answered
                                if(progress!=lastProgress) { status(progress); lastProgress=progress }
                            }
                            if(stored && answered && row.status=="completed") {
                                val receipt=checkNotNull(Json.parseToJsonElement(row.contextJson).jsonObject["externalAgentReceipt"]?.jsonObject)
                                check(receipt["sessionClosed"]==JsonPrimitive(true) && receipt["actualPhoneCalls"]==JsonPrimitive(fresh.size))
                                completedRun=id
                            }
                        }
                        check(chain.size<=2) { "Verified file read should not queue another goal segment" }
                        if(completedRun!=null && liveGoal.status==GoalStatus.COMPLETE) {
                            check(chain==listOf(parent.id,completedRun))
                            val completed=requireGoalRunBinding(liveGoal,rows.getValue(completedRun))
                            check(goalCompletionProofsMatch(completed,liveGoal))
                            val state=jobs().single().state
                            if(state.isFinished) {
                                check(state==WorkInfo.State.SUCCEEDED)
                                check(!app.goalWaits.arm(wait))
                                check(jobs().single().id==originalJob)
                                status("same_goal_real_pc_file_result_verified")
                                return@withTimeout
                            }
                        } else if(completedRun==null) {
                            val tip=rows.getValue(chain.last())
                            check(!headless || app.goalWaits.store.get(goal.id)?.foregroundRetry!=true) {
                                "Android requires the app to be foregrounded for this retry"
                            }
                            check(liveGoal.status in setOf(GoalStatus.ACTIVE,GoalStatus.WAITING)) {
                                "Fixture goal ended without the verified answer: "+liveGoal.status.name
                            }
                            if(liveGoal.status==GoalStatus.ACTIVE && tip.status in setOf("failed","interrupted","cancelled","paused")) {
                                val decision=goalRestartDecision(tip,liveGoal,access.scopeKey,System.currentTimeMillis(),
                                    goalRunEffectsUnresolved(tip,access.scopeKey),useNativeBudget=true)
                                check(decision is GoalSegmentDecision.Continue) {
                                    "Fixture goal cannot resume: "+tip.status+" "+(decision as? GoalSegmentDecision.Pause)?.reason?.name
                                }
                            }
                        }
                        delay(250)
                    }
                }
            }
            if(headless)verifyRecovery() else ActivityScenario.launch(MainActivity::class.java).use { verifyRecovery() }
            assertEquals(secret,workspace.read(file))
        } finally {
            withContext(NonCancellable) {
                val current=checkNotNull(chat.project(project.id))
                check(current.title==tag && current.workspaceKey==project.id && current.settings==settings)
                check(chat.threads.first().filter {it.projectId==project.id}.map {it.id}==listOf(room.id))
                coordinator.goalMutation.lock()
                try {
                    coordinator.goals.loadGuarded(access)?.let { latest ->
                        if(latest.status!=GoalStatus.COMPLETE)coordinator.goals.saveGuarded(access,latest.copy(status=GoalStatus.PAUSED))
                    }
                } finally { coordinator.goalMutation.unlock() }
                withContext(Dispatchers.Main.immediate) { coordinator.stopThreadWork(room.id) }
                withTimeout(30_000) {
                    while(chat.runsForThread(room.id).any {
                            it.status in setOf("queued","running","waiting_approval") ||
                                com.user.localagent.voice.RunKeepAlive.snapshot(it.id).active
                        } ||
                        withContext(Dispatchers.Main.immediate){coordinator.executionForThread(room.id)!=null})delay(100)
                }
                coordinator.goals.loadGuarded(access)?.let { savedGoal ->
                    app.goalWaits.store.get(savedGoal.id)?.let {wait->
                        check(wait.threadId==room.id && wait.branchId==room.activeBranchId)
                        app.goalWaits.cancel(wait)
                        app.goalWaits.store.get(savedGoal.id)?.let {app.goalWaits.store.remove(it)}
                    }
                }
                waitId?.let { WorkManager.getInstance(context).cancelUniqueWork("goal-wait-"+it).result.get(10,TimeUnit.SECONDS) }
                coordinator.goalMutation.withLock {
                    check(!workspace.state.value.external && workspace.list().all {it.path==file})
                    workspace.discard()
                    chat.deleteProject(project.id,true)
                    check(chat.project(project.id)==null)
                }
                status("qa_project_removed")
            }
        }
    }
}
