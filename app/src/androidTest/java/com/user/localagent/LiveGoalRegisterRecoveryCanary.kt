package com.user.localagent

import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.user.localagent.compute.PcComputeSettings
import com.user.localagent.compute.PcRegistrationOffline
import com.user.localagent.compute.PcTransport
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
    @Test fun scopedOfflineParentResumesThroughRealPcAndReadsTheFixtureOnce() = verifyRecovery(firstFileMissing=false)

    @Test fun scopedOfflineParentRecoversFromMissingPrimaryAndReadsBackupOnce() = verifyRecovery(firstFileMissing=true)

    @Test fun scopedOfflineParentFindsTheBackupAfterThePrimaryReadFails() =
        verifyRecovery(firstFileMissing=true,discoverBackup=true)

    @Test fun scopedOfflineParentDiscoversAnUnspecifiedBackup() =
        verifyRecovery(firstFileMissing=true,discoverBackup=true,blindBackup=true)

    @Test fun scopedOfflineParentFinishesAQuotedReportFromADiscoveredFile() =
        verifyRecovery(firstFileMissing=true,discoverBackup=true,blindBackup=true,quoteSource=true)

    @Test fun scopedOfflineParentVerifiesAQuoteBeyondTheSavedExcerpt() =
        verifyRecovery(firstFileMissing=true,discoverBackup=true,blindBackup=true,quoteSource=true,lateQuote=true)

    @Test fun scopedOfflineParentPagesThroughALargeDiscoveredFile() =
        verifyRecovery(firstFileMissing=true,discoverBackup=true,blindBackup=true,quoteSource=true,lateQuote=true,pagedQuote=true)

    @Test fun scopedOfflineParentRestartsAfterTheProjectFileChanges() =
        verifyRecovery(firstFileMissing=true,discoverBackup=true,blindBackup=true,quoteSource=true,lateQuote=true,pagedQuote=true,versionChange=true)

    @Test fun scopedOfflineGoalReadsOfficialWebFallbackAfterTheFirstSourceFails() =
        verifyRecovery(firstFileMissing=false,publicPage=true)

    @Test fun scopedOfflineGoalFindsAnUnspecifiedOfficialWebSource() =
        verifyRecovery(firstFileMissing=false,publicPage=true,discoverPublicSource=true)

    @Test fun scopedOfflineGoalVerifiesAReportFromAnUnspecifiedOfficialWebSource() =
        verifyRecovery(firstFileMissing=false,publicPage=true,discoverPublicSource=true,quotePublicSource=true)

    @Test fun interruptedReadCheckpointContinuesThroughRealPcAndAnswersTheOriginalGoal() =
        verifyRecovery(firstFileMissing=false,interruptedRead=true)

    @Test fun pairedPcConfirmationAdvancesTheBackoffAndResumesTheOriginalGoal() =
        verifyRecovery(firstFileMissing=false, reconnectWake=ReconnectWake.SCHEDULER)

    @Test fun verifiedPcSignalWakesTheWaitingGoalThroughTheAppObserver() =
        verifyRecovery(firstFileMissing=false, reconnectWake=ReconnectWake.APP_OBSERVER)

    private enum class ReconnectWake { SCHEDULER, APP_OBSERVER }

    private fun verifyRecovery(
        firstFileMissing:Boolean,
        discoverBackup:Boolean=false,
        blindBackup:Boolean=false,
        quoteSource:Boolean=false,
        lateQuote:Boolean=false,
        pagedQuote:Boolean=false,
        versionChange:Boolean=false,
        publicPage:Boolean=false,
        discoverPublicSource:Boolean=false,
        quotePublicSource:Boolean=false,
        reconnectWake:ReconnectWake?=null,
        interruptedRead:Boolean=false,
    ) = runBlocking(Dispatchers.IO) {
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
        if (reconnectWake == ReconnectWake.APP_OBSERVER) {
            check(app.goalWaits.store.all().none { GoalWaitPolicy.dueAt(it) != null }) {
                "The connection signal test requires an idle goal scheduler"
            }
        }
        val model=ExternalAgentSettings.MODEL_ID
        val authority=ExternalAgentSettings.get(context,model).capture()
        check(authority.enabled && authority.allowsPersonalData && PcComputeSettings.get(context).snapshot()!=null)
        val pcRevision=PcComputeSettings.get(context).captureTextAuthority().revision
        val tag="qa-goal-reconnect-"+UUID.randomUUID()
        val backupFolder=if(blindBackup)"revisions-"+UUID.randomUUID().toString().take(8) else "backups"
        val archivedFile=if(blindBackup)"$backupFolder/2026-12-01-confirmation.txt" else "$backupFolder/archive.txt"
        val file=when {
            blindBackup -> "$backupFolder/2026-12-04-confirmation.txt"
            discoverBackup -> "$backupFolder/latest-confirmation.txt"
            else -> "fixture.txt"
        }
        val missing="primary.txt"
        val page="https://go.dev/doc/faq"
        val officialDate=Regex("""2009년\s*11월\s*10일|2009[-./]11[-./]10|November 10, 2009""")
        val officialDatePages=setOf(page,"https://go.dev/blog/experiment","https://go.dev/blog/toward-go2",
            "https://go.dev/blog/why-generics")
        val missingPage="https://go.dev/doc/ziphap-continuity-reference-unavailable"
        val secret="CHECK-"+UUID.randomUUID().toString().replace("-","").uppercase().take(18)
        val body=if(lateQuote)List(if(pagedQuote)137 else 24) {"Earlier log line ${it+1}: verified the facility equipment before opening."}
            .joinToString("\n",postfix="\n$secret") else secret
        val initialBody=if(versionChange)body.replace(secret,"CHECK-OLD-FIXTURE-SENTINEL") else body
        val allowed=when {
            discoverPublicSource -> setOf("read_webpage","search_web")
            publicPage -> setOf("read_webpage")
            discoverBackup -> setOf("read_project_file","list_project_files")
            else -> setOf("read_project_file")
        }
        val settings=ProjectSettings(modelId=model,useOwnerMemory=false,learnOwnerFacts=false,disabledTools=ToolRegistry.definitions.keys-allowed)
        val project=chat.createProject(tag,settings)
        val room=chat.createThread(project.id,tag)
        val workspace=app.workspaceFor(project.id)
        val access=chat.accessScope(room.id)
        fun status(stage:String)=test.sendStatus(2,Bundle().apply {putString("goalReconnectStage",stage)})
        val waitIds=mutableSetOf<String>()
        try {
            check(!workspace.state.value.external && workspace.list().isEmpty())
            if(discoverBackup)workspace.write(archivedFile,"Superseded confirmation")
            if(!publicPage)workspace.write(file,initialBody)
            val proof=when {
                quotePublicSource -> GoalProofTarget(GoalProofKind.PUBLIC_SITE_QUOTE,"https://go.dev")
                discoverPublicSource -> null
                quoteSource -> GoalProofTarget(GoalProofKind.PROJECT_FILE_QUOTE,".")
                blindBackup -> null
                publicPage -> GoalProofTarget(GoalProofKind.PUBLIC_PAGE_READ,page)
                else -> GoalProofTarget(GoalProofKind.PROJECT_FILE_READ,file)
            }
            val criterionText=when {
                quotePublicSource -> checkNotNull(proof).publicSiteQuoteCriterion()
                discoverPublicSource -> "Go 프로젝트의 공개 날짜를 공식 출처에서 확인하고 원래 대화에 출처와 함께 답하기"
                proof==null -> "원래 파일을 확인하고, 열 수 없으면 프로젝트에 남아 있는 최신 확인 코드와 근거를 알려 주세요."
                quoteSource -> proof.projectFileQuoteCriterion()
                publicPage -> proof.publicPageReadCriterion()
                else -> proof.projectFileReadCriterion()
            }
            val text=if(discoverPublicSource)
                "먼저 「$missingPage」에서 Go 프로젝트가 오픈소스로 공개된 정확한 날짜를 확인해 주세요. 이 페이지를 열 수 없으면 Go 프로젝트의 공식 공개 자료에서 근거를 찾아, 날짜와 실제로 읽은 출처 주소를 한국어로 알려 주세요."+
                    (if(quotePublicSource)" 주소를 백틱으로 감싸고, 날짜가 들어 있는 영어 원문 한 문장을 별도의 줄에 그대로 인용해 주세요.\n$criterionText" else "")
            else if(publicPage)
                "먼저 「$missingPage」에서 Go 프로젝트가 공개된 날짜를 찾아 주세요. 첫 주소를 열 수 없으면 공식 FAQ 「$page」 본문을 확인해서 날짜와 출처를 한국어로 알려 주세요."
            else if(quoteSource)
                "현재 프로젝트의 primary.txt에서 확인 코드를 찾아 주세요. 열 수 없으면 프로젝트 안에서 대체 파일을 찾아 주세요. 가능하면 날짜가 최근인 자료를 먼저 살펴봐 주세요. "+
                    (if(pagedQuote)"큰 파일은 앞에서부터 구간을 이어 읽고 마지막 줄의 확인 코드를 찾아 주세요. " else "")+
                    "상대 경로는 백틱으로 감싸고 코드는 답변에서 따로 한 줄로 인용해 주세요. 파일은 변경하지 마세요.\n$criterionText"
            else if(blindBackup)
                "현재 프로젝트의 primary.txt에서 확인 코드를 알려 주세요. 그 파일을 열 수 없으면 프로젝트에 남아 있는 가장 최신 확인 코드를 찾아 근거와 함께 알려 주세요. 파일은 변경하지 마세요."
            else if(discoverBackup)
                "현재 프로젝트에서 먼저 primary.txt를 열어 확인 코드를 알려주세요. 파일이 없어 열리지 않으면 backups 폴더에 어떤 파일이 있는지 확인하고 최신 확인 코드를 찾아 주세요. 파일은 변경하지 마세요."
            else if(firstFileMissing)
                "현재 프로젝트에서 먼저 primary.txt를 직접 열어 확인 코드를 알려주세요. 파일이 없어 열리지 않으면 백업 fixture.txt에서 코드를 확인해 주세요. 파일은 변경하지 마세요."
            else "현재 프로젝트에서 fixture.txt 파일을 정확히 한 번 읽고 실제 확인 코드를 답하세요. 파일은 변경하지 마세요."
            val user=chat.addMessage(room.id,room.activeBranchId,"user",text)
            val parent=chat.createRun(room.id,room.activeBranchId,user.id,model)
            val goal=coordinator.goals.saveGuarded(access,GoalDefinition(threadId=room.id,projectId=project.id,outcome=text,
                criteria=listOf(GoalCriterion(text=criterionText,proofTarget=proof)),status=GoalStatus.ACTIVE,linkedRunIds=listOf(parent.id)))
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
            val checkpoint=RustExecutionJournal(goalJournalBinding(request,access.scopeKey).toString(),profile.toString()).use { journal ->
                if(interruptedRead) {
                    val call=ToolRegistry.validate(ToolCall("interrupted-fixture-read","read_project_file",
                        buildJsonObject {put("path",file)}))
                    journal.begin(goalJournalBinding(request,access.scopeKey).toString(),call)
                    Json.parseToJsonElement(journal.checkpoint()).jsonObject
                } else Json.parseToJsonElement(journal.sealCheckpoint()).jsonObject
            }
            check(checkpoint.getValue("calls").jsonArray.size==if(interruptedRead)1 else 0)
            val contextJson=JsonObject(Json.parseToJsonElement(request.toJson()).jsonObject+
                mapOf("sharedEngineState" to checkpoint,"goalActiveMs" to JsonPrimitive(1L))).toString()
            val saved=if(interruptedRead) {
                chat.checkpointRun(parent.id,contextJson)
                val original=checkNotNull(chat.run(parent.id))
                checkNotNull(chat.recoverOrphanedRun(original)).also {
                    check(it.errorCode=="process_restarted" && !goalRunEffectsUnresolved(it,access.scopeKey))
                    status("interrupted_read_checkpoint")
                }
            } else {
                chat.updateRun(parent.id,"paused",CloudStartupFailure(CloudStartupStage.REGISTER,PcRegistrationOffline()).code,contextJson).also {
                    check(goalTransientFailure(it))
                    status("synthetic_offline_checkpoint")
                }
            }

            suspend fun verifyRecovery() {
                coordinator.recoverVisibleGoal(parent.id,room.id)
                val initial=if(interruptedRead)null else checkNotNull(app.goalWaits.store.get(goal.id)).also {
                    waitIds += it.id
                    check(it.matchesTransientParent(saved))
                    check(it.pcRetries == 1 && it.retryAt != null && it.observedEvent == WakeEvent.TIME_REACHED)
                    check((it.condition as WaitCondition.AtTime).atEpochMillis == it.createdAt)
                }
                val work=WorkManager.getInstance(context)
                suspend fun jobs(wait: GoalWaitRecord)=withContext(Dispatchers.IO) {
                    work.getWorkInfosForUniqueWork("goal-wait-"+wait.id).get(10,TimeUnit.SECONDS)
                }
                val wait = if (initial==null) null else if (reconnectWake != null) {
                    val backoff = if (reconnectWake == ReconnectWake.APP_OBSERVER) initial else initial.copy(
                        id = UUID.randomUUID().toString(),
                        pcRetries = 1,
                        retryAt = System.currentTimeMillis() + 5 * 60_000,
                    )
                    waitIds += backoff.id
                    if (backoff != initial) {
                        check(app.goalWaits.store.replace(backoff, initial))
                        work.cancelUniqueWork("goal-wait-"+initial.id).result.get(10,TimeUnit.SECONDS)
                        check(app.goalWaits.arm(backoff))
                    }
                    val future = checkNotNull(GoalWaitPolicy.dueAt(backoff))
                    check(future - System.currentTimeMillis() > 5_000)
                    if (reconnectWake == ReconnectWake.APP_OBSERVER) {
                        val field = PcTransport::class.java.getDeclaredField("reachability")
                        field.isAccessible = true
                        val reachability = field.get(null) as PcReachability
                        val previousEvent = reachability.connectionEvents.value
                        // Seed only the lost health observation in memory. The next health request uses the paired PC.
                        reachability.disconnectedSince(reachability.lastSuccess())
                        checkNotNull(PcTransport(context).available())
                        check(reachability.connectionEvents.value > previousEvent)
                    } else {
                        checkNotNull(PcTransport(context).available())
                        app.goalWaits.onPcAvailable()
                    }
                    val accelerated = withTimeout(15_000L) {
                        var candidate = app.goalWaits.store.get(goal.id)
                        while (candidate == null || candidate.id == backoff.id) {
                            delay(100)
                            candidate = app.goalWaits.store.get(goal.id)
                        }
                        candidate
                    }
                    waitIds += accelerated.id
                    check(accelerated.retryAt == null && accelerated.matchesTransientParent(saved))
                    if (reconnectWake == ReconnectWake.APP_OBSERVER) {
                        checkNotNull(PcTransport(context).available())
                    } else {
                        app.goalWaits.onPcAvailable()
                    }
                    check(System.currentTimeMillis() < future)
                    check(app.goalWaits.store.get(goal.id)?.id == accelerated.id)
                    status(if (reconnectWake == ReconnectWake.APP_OBSERVER) "app_observer_accelerated_wait"
                        else "verified_pc_accelerated_existing_wait")
                    accelerated
                } else {
                    coordinator.recoverVisibleGoal(parent.id, room.id)
                    initial
                }
                val originalJob = if(wait==null)null else withTimeout(15_000L) {
                    var currentJobs = jobs(wait)
                    while (currentJobs.isEmpty()) {
                        delay(100)
                        currentJobs = jobs(wait)
                    }
                    currentJobs.single().id
                }
                if(wait!=null)status("one_retry_registered")
                var lastProgress=""
                var versionChanged=false
                withTimeout(if(headless && !pagedQuote && !quotePublicSource)220_000L else if(headless)290_000L else 420_000L) {
                    while(true) {
                        val (liveGoal,rows)=coordinator.goalMutation.withLock {
                            checkNotNull(coordinator.goals.loadGuarded(access)) to chat.runsForThread(room.id).associateBy {it.id}
                        }
                        val chain=liveGoal.linkedRunIds
                        check(liveGoal.id==goal.id && chain.firstOrNull()==parent.id && chain.toSet()==rows.keys)
                        var readSource:String?=null
                        var completedRun:String?=null
                        var missingRead=false
                        var listedBackups=false
                        var listedRoot=false
                        var inspectedArchive=false
                        var firstPageReadFailed=false
                        val verifiedOfficialPages=mutableSetOf<String>()
                        var initialFullAttempt=false
                        var nextFileOffset:Int?=0
                        var filePageCount=0
                        var versionRefused=false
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
                                if(publicPage) {
                                    if(discoverPublicSource && step.tool=="search_web") {
                                        check(firstPageReadFailed)
                                        continue
                                    }
                                    when(step.arguments["url"]) {
                                        JsonPrimitive(missingPage) -> {
                                            check(!firstPageReadFailed && readSource==null)
                                            check(step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied)
                                            firstPageReadFailed=true
                                        }
                                        JsonPrimitive(page) -> {
                                            check(firstPageReadFailed && (discoverPublicSource || readSource==null))
                                            check(step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied)
                                            readSource=id
                                            verifiedOfficialPages+=page
                                        }
                                        else -> if(discoverPublicSource) {
                                            check(firstPageReadFailed)
                                            val target=step.arguments.getValue("url").jsonPrimitive.content.substringBefore('#').substringBefore('?')
                                            if(target in officialDatePages && step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied){
                                                verifiedOfficialPages+=target
                                                readSource=id
                                            }
                                        } else {
                                            error("Unexpected destination in the official web fixture")
                                        }
                                    }
                                    continue
                                }
                                if(step.tool=="list_project_files") {
                                    check(discoverBackup && missingRead && readSource==null && !listedBackups)
                                    check(step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied)
                                    val path=step.arguments["path"]
                                    if(blindBackup && (path==null || path==JsonPrimitive("") || path==JsonPrimitive("."))) {
                                        check(!listedRoot)
                                        listedRoot=true
                                    } else {
                                        check(path==JsonPrimitive(backupFolder))
                                        check(!blindBackup || listedRoot)
                                        listedBackups=true
                                    }
                                    continue
                                }
                                if(firstFileMissing && step.arguments["path"]==JsonPrimitive(missing)) {
                                    check(!missingRead && readSource==null) { "Missing primary was retried or checked after the backup" }
                                    check(step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied) {
                                        "Primary read was not recorded as a failed read with no change"
                                    }
                                    missingRead=true
                                    continue
                                }
                                if(blindBackup && step.arguments["path"]==JsonPrimitive(archivedFile)) {
                                    check(missingRead && listedBackups && !inspectedArchive)
                                    check(step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied)
                                    inspectedArchive=true
                                    continue
                                }
                                check(step.arguments["path"]==JsonPrimitive(file))
                                check(!firstFileMissing || missingRead) { "Backup was read before the primary attempt" }
                                check(!discoverBackup || listedBackups) { "Backup was read before its folder was inspected" }
                                if(versionChange && step.evidence.summary==com.user.localagent.workspace.PROJECT_FILE_VERSION_CHANGED) {
                                    check(versionChanged && step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied)
                                    check(step.arguments["expectedSha256"]==JsonPrimitive(goalDigest(initialBody)))
                                    versionRefused=true
                                    nextFileOffset=0
                                    filePageCount=0
                                    readSource=null
                                    continue
                                }
                                if(step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied) {
                                    if(pagedQuote){
                                        val offset=step.arguments["offset"]?.jsonPrimitive?.int
                                        if(offset==null){
                                            check(!initialFullAttempt && filePageCount==0 && step.evidence.outcomeProof==null)
                                            initialFullAttempt=true
                                        } else {
                                            check(offset==nextFileOffset && step.evidence.outcomeProof!=null)
                                            val version=if(versionRefused)body else initialBody
                                            if(offset>0)check(step.arguments["expectedSha256"]==JsonPrimitive(goalDigest(version)))
                                            nextFileOffset=com.user.localagent.workspace.ProjectTextPage.slice(version,offset).nextOffset
                                            filePageCount++
                                            if(versionChange && offset==0 && !versionChanged) {
                                                check(workspace.read(file)==initialBody)
                                                workspace.write(file,body,goalDigest(initialBody))
                                                versionChanged=true
                                                status("fixture_version_changed_after_first_page")
                                            }
                                            if(nextFileOffset==null)readSource=id
                                        }
                                    } else {
                                        check(readSource==null) { "Fixture was read more than once" }
                                        readSource=id
                                    }
                                } else check(step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied) {
                                    "Uncertain read attempt in fixture goal"
                                }
                            }
                            val stored=readSource!=null && child.goalWorkObservations.any {item->item.jsonObject.let {observed->
                                val excerpt=observed.getValue("excerpt").jsonPrimitive.content
                                observed["sourceRunId"]==JsonPrimitive(readSource) &&
                                    observed["tool"]==JsonPrimitive(if(publicPage)"read_webpage" else "read_project_file") &&
                                    (if(lateQuote) secret !in excerpt && observed["partial"]==JsonPrimitive(true) &&
                                        (observed["projectQuote"] as? JsonObject)?.get("lineDigests")?.jsonArray?.contains(JsonPrimitive(goalDigest(secret)))==true
                                    else if(discoverPublicSource)verifiedOfficialPages.any {it in excerpt} &&
                                        (!quotePublicSource || observed["publicQuote"] is JsonObject)
                                    else excerpt.contains(if(publicPage)page else secret))
                            }}
                            val answer=chat.assistantForRun(id)?.text.orEmpty()
                            val answered=if(publicPage)
                                verifiedOfficialPages.any {it in answer} && officialDate.containsMatchIn(answer)
                            else secret in answer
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
                        if(discoverPublicSource && !quotePublicSource && completedRun!=null && jobs(checkNotNull(wait)).single().state==WorkInfo.State.SUCCEEDED) {
                            check(firstPageReadFailed && verifiedOfficialPages.isNotEmpty())
                            check(!liveGoal.completionReady && liveGoal.status!=GoalStatus.COMPLETE)
                            status("unspecified_official_web_source_answered")
                            return@withTimeout
                        }
                        if(blindBackup && !quoteSource && completedRun!=null && jobs(checkNotNull(wait)).single().state==WorkInfo.State.SUCCEEDED) {
                            check(missingRead && listedRoot && listedBackups)
                            check(rows.getValue(completedRun).let { file.substringAfterLast('/') in chat.assistantForRun(it.id)?.text.orEmpty() })
                            check(!liveGoal.completionReady && liveGoal.status!=GoalStatus.COMPLETE)
                            status("unspecified_latest_backup_answered")
                            return@withTimeout
                        }
                        check(chain.size<=2) { "Verified file read should not queue another goal segment" }
                        if(completedRun!=null && liveGoal.status==GoalStatus.COMPLETE) {
                            check(chain==listOf(parent.id,completedRun))
                            val completed=requireGoalRunBinding(liveGoal,rows.getValue(completedRun))
                            check(goalCompletionProofsMatch(completed,liveGoal))
                            val state=wait?.let {jobs(it).single().state} ?: WorkInfo.State.SUCCEEDED
                            if(state.isFinished) {
                                check(state==WorkInfo.State.SUCCEEDED)
                                if(wait!=null) {
                                    check(!app.goalWaits.arm(wait))
                                    check(jobs(wait).single().id==originalJob)
                                } else {
                                    check(app.goalWaits.store.get(goal.id)==null)
                                    check(completed.goalLedger.none { it.sourceRunId==parent.id })
                                    status("interrupted_read_goal_complete")
                                }
                                if(firstFileMissing){check(missingRead);status("missing_primary_backup_verified")}
                                if(discoverBackup){check(listedBackups);status("different_tool_found_backup")}
                                if(quoteSource){check(listedRoot);status("discovered_source_quote_goal_complete")}
                                if(lateQuote)status("late_source_quote_goal_complete")
                                if(pagedQuote){check(filePageCount>=3);status("all_project_pages_verified")}
                                if(versionChange){check(versionChanged && versionRefused);status("stale_page_refused_and_fresh_snapshot_verified")}
                                if(publicPage){check(firstPageReadFailed);status("official_web_fallback_verified")}
                                if(quotePublicSource)status("discovered_public_source_quote_goal_complete")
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
            if(publicPage)check(workspace.list().isEmpty()) else assertEquals(body,workspace.read(file))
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
                for (waitId in waitIds) {
                    WorkManager.getInstance(context).cancelUniqueWork("goal-wait-"+waitId).result.get(10,TimeUnit.SECONDS)
                }
                coordinator.goalMutation.withLock {
                    check(!workspace.state.value.external)
                    if(discoverBackup) {
                        check(workspace.list().all {it.path==backupFolder&&it.directory})
                        if(workspace.list().isNotEmpty())
                            check(workspace.list(backupFolder).all {it.path in setOf(file,archivedFile)&&!it.directory})
                    } else check(workspace.list().all {it.path==file&&!it.directory})
                    workspace.discard()
                    chat.deleteProject(project.id,true)
                    check(chat.project(project.id)==null)
                }
                status("qa_project_removed")
            }
        }
    }
}
