package com.user.localagent

import com.user.localagent.core.*
import com.user.localagent.workspace.PROJECT_FILE_VERSION_CHANGED
import com.user.localagent.workspace.ProjectTextPage
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Host-only encrypted ledger; never an action grant or current-segment completion proof. */
data class GoalLedgerEntry(val sourceRunId:String,val stepIndex:Int,val step:HarnessStep) {
    init {require(sourceRunId.isNotBlank()&&sourceRunId.length<=100&&sourceRunId.none {it.code<32});require(stepIndex in 0 until WorkSegments.STEP_BUDGET)}
    override fun equals(other:Any?):Boolean=other is GoalLedgerEntry&&sourceRunId==other.sourceRunId&&stepIndex==other.stepIndex&&
        step.tool==other.step.tool&&step.arguments==other.step.arguments&&step.evidence==other.step.evidence
    override fun hashCode():Int=java.util.Objects.hash(sourceRunId,stepIndex,step.tool,step.arguments,step.evidence)
    internal fun json():JsonObject=buildJsonObject {
        put("sourceRunId",sourceRunId);put("stepIndex",stepIndex);put("tool",step.tool);put("arguments",step.arguments)
        put("state",step.evidence.state.name);put("summary",step.evidence.summary);put("effectNotApplied",step.evidence.effectNotApplied)
        step.evidence.continuationId?.let {put("continuationId",it)}
        step.evidence.progressDigest?.let {put("progressDigest",it)}
        step.evidence.auditId?.let {put("auditId",it)}
        step.evidence.outcomeProof?.let {put("outcomeProof",it)}
        step.evidence.observationDigest?.let {put("observationDigest",it)}
    }
    companion object {
        internal fun parse(o:JsonObject):GoalLedgerEntry {
            require(o.keys.all {it in setOf("sourceRunId","stepIndex","tool","arguments","state","summary","effectNotApplied","continuationId","progressDigest","auditId","outcomeProof","observationDigest")})
            fun s(key:String)=o.getValue(key).jsonPrimitive.let {require(it.isString);it.content}
            val tool=s("tool");val args=o.getValue("arguments").jsonObject
            val state=VerificationState.valueOf(s("state"))
            val definition=ToolRegistry.definitions.getValue(tool)
            if(state==VerificationState.FAILED)require(args.keys.all {it in definition.arguments})
            else ToolRegistry.validate(ToolCall("goal-ledger",tool,args))
            val index=o.getValue("stepIndex").jsonPrimitive.let {require(!it.isString);it.int}
            val noEffect=o.getValue("effectNotApplied").jsonPrimitive.let {require(!it.isString);it.boolean}
            return GoalLedgerEntry(s("sourceRunId"),index,HarnessStep(tool,args,StepEvidence(tool,state,s("summary"),
                o["continuationId"]?.jsonPrimitive?.let {require(it.isString);it.content},noEffect,
                o["progressDigest"]?.jsonPrimitive?.let {require(it.isString);it.content},
                o["auditId"]?.jsonPrimitive?.let {require(it.isString);it.content},
                o["outcomeProof"]?.jsonPrimitive?.let {require(it.isString);it.content},
                o["observationDigest"]?.jsonPrimitive?.let {require(it.isString);it.content})))
        }
    }
}

internal fun goalDigest(text:String):String=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") {"%02x".format(it)}
internal fun goalCanonical(value:JsonElement):String=when(value) {
    is JsonObject->value.keys.sorted().joinToString(prefix="{",postfix="}") {JsonPrimitive(it).toString()+":"+goalCanonical(value.getValue(it))}
    is JsonArray->value.joinToString(prefix="[",postfix="]") {goalCanonical(it)}
    else->value.toString()
}
private val goalBrowserTools=AppBrowserToolCatalog.names+PcBrowserToolCatalog.names

private fun progressRelevant(tool:String):Boolean=tool !in GoalToolCatalog.names&&
    tool !in setOf(GoalProgressToolCatalog.READ,GoalProgressToolCatalog.VERIFY,GoalWaitToolCatalog.WAIT,
        "get_current_datetime","get_agent_capabilities")&&tool !in SkillToolCatalog.names

/** The model receives the usual tool output. Only a hash of the observed result is carried in the ledger. */
internal fun observedGoalProgress(call:ToolCall,result:ToolResult):String? {
    if(result.id!=call.id||!result.success||result.verification!=VerificationState.VERIFIED||result.effectNotApplied||!progressRelevant(call.name))return null
    val content=result.content
    if(content.isBlank()||content.length>128_000)return null
    val payload=runCatching {Json.parseToJsonElement(content) as? JsonObject}.getOrNull()
    val observation=when {
        call.name in goalBrowserTools -> {
            val page=payload?:return null
            if(result.verificationSummary==com.user.localagent.compute.PC_DESTINATION_OBSERVED) {
                val destination=com.user.localagent.compute.pcNavigationDestination(call,page)?:return null
                return goalDigest("link\n"+destination)
            }
            if (result.verificationSummary == BrowserNavigationRule.VERIFIED_SUMMARY) {
                if (page["navigationRuleStatus"] != JsonPrimitive("verified")) return null
                val url = (page["url"] as? JsonPrimitive)?.contentOrNull ?: return null
                val destination = runCatching { java.net.URI(url).normalize() }.getOrNull() ?: return null
                if (destination.scheme != "https" || destination.host == null || destination.rawUserInfo != null ||
                    destination.port !in setOf(-1, 443) || destination.rawQuery != null || destination.rawFragment != null) return null
                return goalDigest("link\n" + destination.host.lowercase(java.util.Locale.ROOT) + destination.rawPath)
            }
            val fields=listOf("url","title","text").map {key->
                page[key]?.jsonPrimitive?.contentOrNull.orEmpty().replace(Regex("\\s+")," ").trim()
            }
            if(fields.drop(1).all(String::isBlank))return null
            JsonArray(fields.map(::JsonPrimitive))
        }
        call.name==GoalProgressToolCatalog.UPDATE -> {
            // Only genuinely completed ledger items qualify. Revision, notes and audit IDs can change on every write.
            val items=(payload?.get("ledger") as? JsonObject)?.get("items") as? JsonArray?:return null
            val done=items.mapNotNull {item->
                val entry=item.jsonObject
                entry["id"]?.takeIf {entry["status"]==JsonPrimitive("done")}
            }.sortedBy {it.toString()}
            if(done.isEmpty())return null
            JsonArray(done)
        }
        call.name=="read_project_file" -> {
            val file=payload?:return null
            if("offset" in call.arguments){
                val page=ProjectTextPage.parse(file,call)?:return null
                return goalDigest(goalCanonical(buildJsonArray {
                    add(file.getValue("path"));add(file.getValue("sha256"));add(JsonPrimitive(page.offset))
                    add(file.getValue("textSha256"));add(JsonPrimitive(page.firstLineComplete));add(JsonPrimitive(page.lastLineComplete))
                }))
            }
            val path=file["path"] as? JsonPrimitive?:return null
            val sha=file["sha256"] as? JsonPrimitive?:return null
            val truncated=file["truncated"] as? JsonPrimitive?:return null
            if(!path.isString||path!=call.arguments["path"]||!sha.isString||
                !sha.content.matches(Regex("[a-f0-9]{64}"))||truncated.isString||truncated.booleanOrNull==null)return null
            JsonArray(listOf(path,sha,truncated))
        }
        payload!=null -> stableGoalObservation(payload)
        else -> JsonPrimitive(content.replace(Regex("\\s+")," ").trim())
    }
    if(observation is JsonObject && observation.isEmpty())return null
    return goalDigest(goalCanonical(observation))
}

private val filteredGoalObservationKeys=setOf("snapshotId","auditId","requestId","runId","callId","elapsedMs",
    "capturedAt","updatedAt","fetchedAt","priceFetchedAt","readToken")

private fun stableGoalObservation(value:JsonElement):JsonElement=when(value) {
    is JsonObject->JsonObject(value.filterKeys {it !in filteredGoalObservationKeys}.mapValues {stableGoalObservation(it.value)})
    is JsonArray->JsonArray(value.map(::stableGoalObservation))
    else->value
}

internal fun goalProgressKey(step:HarnessStep):String? {
    if(step.evidence.state!=VerificationState.VERIFIED||step.evidence.effectNotApplied||!progressRelevant(step.tool))return null
    (step.evidence.progressDigest ?: step.evidence.observationDigest)?.let {
        val kind=if(step.tool in goalBrowserTools)"browser-page" else step.tool
        return "$kind:$it"
    }
    // Argument changes alone never establish a new observed result.
    return null
}

internal fun goalOutcomeProof(call:ToolCall,result:ToolResult,allowPublicSiteQuote:Boolean=false):String? {
    if(result.id!=call.id||!result.success||result.effectNotApplied||result.verification!=VerificationState.VERIFIED)return null
    if(!goalCriterionEvidenceTool(call.name)||result.content.length>40_000)return null
    val actual=runCatching {Json.parseToJsonElement(result.content).jsonObject}.getOrNull()?:return null
    if(call.name=="read_project_file" && "offset" in call.arguments) {
        if(ProjectTextPage.parse(actual,call)==null)return null
        return pagedProjectReadProof(call.arguments,observedGoalProgress(call,result))
    }
    connectorGoalProof(call,actual)?.let {return goalOutcomeDigest(it)}
    if(call.name=="read_webpage") {
        val url=(call.arguments["url"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
        val text=(actual["text"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
        if(actual["untrustedSourceData"]!=JsonPrimitive(true)||text.isBlank()||
            ConversationPrivacy.matchKind(text)==ConversationPrivacy.MatchKind.CREDENTIAL)return null
        if(actual["url"]==JsonPrimitive(url)) {
            val proof=GoalProofTarget(GoalProofKind.PUBLIC_PAGE_READ,url)
            runCatching {proof.validate();goalOutcomeDigest(proof)}.getOrNull()?.let {return it}
        }
        return if(allowPublicSiteQuote && GoalPublicQuoteWitness.matchesObservedAddress(url,actual))
            publicReadQuoteProof(url,observedGoalProgress(call,result)) else null
    }
    if(call.name!=PcBrowserToolCatalog.READ) {
        val sha=(actual["sha256"] as? JsonPrimitive)?.takeIf {it.isString}?.content
        if(sha==null||!sha.matches(Regex("[a-f0-9]{64}")))return null
    }
    val proof=when(call.name) {
        "save_browser_pdf"-> {
            if(actual["mimeType"]!=JsonPrimitive("application/pdf")||
                (actual["pages"]?.jsonPrimitive?.intOrNull?:0)<1||actual["fileName"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())return null
            if("certificateYear" in call.arguments || "certificateCourse" in call.arguments){
                val course=call.arguments["certificateCourse"]?.jsonPrimitive?.contentOrNull?:return null
                val year=call.arguments["certificateYear"]?.jsonPrimitive?.contentOrNull?:return null
                if(call.arguments["browser"]!=JsonPrimitive("pc") || actual["certificateCourse"]!=JsonPrimitive(course) ||
                    actual["certificateCompletionYear"]!=year.toIntOrNull()?.let(::JsonPrimitive))return null
                return runCatching {
                    val target=JsonArray(listOf(JsonPrimitive(year),JsonPrimitive(course))).toString()
                    goalOutcomeDigest(GoalProofTarget(GoalProofKind.KAIRB_CERTIFICATE,target).validate())
                }.getOrNull()
            }
            val source=actual["sourceSha256"]?.jsonPrimitive?.contentOrNull
                ?.takeIf {it.matches(Regex("[a-f0-9]{64}"))}?:return null
            return goalBrowserPdfDigest(source)
        }
        "save_public_pdf"-> {
            if(actual["mimeType"]!=JsonPrimitive("application/pdf")||
                (actual["pages"]?.jsonPrimitive?.intOrNull?:0)<1||actual["fileName"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())return null
            val target=call.arguments.getValue("url").jsonPrimitive.content
            if(actual["sourceUrl"]!=JsonPrimitive(target))return null
            GoalProofTarget(GoalProofKind.PUBLIC_PDF_SOURCE,target)
        }
        "read_project_file" -> {
            val path=(call.arguments["path"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
            val text=(actual["text"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
            if(actual["path"]!=JsonPrimitive(path)||actual["truncated"]!=JsonPrimitive(false)||
                actual["sha256"]!=JsonPrimitive(goalDigest(text)))return null
            GoalProofTarget(GoalProofKind.PROJECT_FILE_READ,path)
        }
        "write_project_file"-> {
            val path=actual["path"]?.jsonPrimitive?.contentOrNull?:return null
            if(actual["verified"]!=JsonPrimitive(true)||path!=call.arguments["path"]?.jsonPrimitive?.contentOrNull)return null
            GoalProofTarget(GoalProofKind.PROJECT_FILE,path)
        }
        PcBrowserToolCatalog.READ-> {
            browserPlaybackProof(call,actual)?.let {return goalOutcomeDigest(it)}
            val title=call.arguments[PcBrowserToolCatalog.COURSE_TITLE]?.jsonPrimitive?.contentOrNull?:return null
            if(actual["verifiedCompletedCourseTitle"]!=JsonPrimitive(title)||
                actual["url"]?.jsonPrimitive?.contentOrNull?.substringBefore('?')!=PcBrowserToolCatalog.KAIRB_COMPLETED_URL)return null
            GoalProofTarget(GoalProofKind.KAIRB_COMPLETED_COURSE,title)
        }
        else->return null
    }
    return runCatching {proof.validate();goalOutcomeDigest(proof)}.getOrNull()
}

private fun browserPlaybackProof(call:ToolCall,actual:JsonObject):GoalProofTarget? {
    if(!BrowserMediaRule.isRuleRead(call.name,call.arguments) ||
        actual["loginRequired"]==JsonPrimitive(true) || actual["blocked"]==JsonPrimitive(true))return null
    val source=(actual["url"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
    val media=actual["playbackEvidence"] as? JsonObject?:return null
    if(media["playbackStatus"]!=JsonPrimitive("ended"))return null
    val position=(media["positionMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?:return null
    val duration=(media["durationMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?:return null
    val player=(media["playerSignature"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
    if(duration !in 1..86_400_000 || position !in maxOf(0L,duration-250)..duration+250 ||
        !player.matches(Regex("[0-9a-f]{32}:[1-9][0-9]{0,7}:[0-9]{1,10}")))return null
    return runCatching {GoalProofTarget(GoalProofKind.BROWSER_PLAYBACK_ENDED,source).validate()}.getOrNull()
}

private fun goalBrowserPdfDigest(sourceSha256:String):String=goalDigest("BROWSER_PDF_SOURCE\n"+sourceSha256)

internal fun goalOutcomeDigest(proof:GoalProofTarget):String=
    if(proof.kind==GoalProofKind.BROWSER_PDF_SOURCE)goalBrowserPdfDigest(goalDigest(proof.target))
    else goalDigest(proof.kind.name+"\n"+proof.target)

internal fun goalCriterionMatches(criterion:GoalCriterion,step:HarnessStep,goal:GoalDefinition?=null):Boolean =
    criterion.proofTarget?.let {
        !it.isReportedSource &&
        (it.kind!=GoalProofKind.PDF_EMAIL_DRAFT || step.tool=="prepare_email" && step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied &&
            goal!=null && it==it.reviewedDraft(goal) && criterion.text==it.connectorCriterion()) &&
        (it.kind !in setOf(GoalProofKind.GMAIL_SENT,GoalProofKind.CALENDAR_EVENT,GoalProofKind.KAIRB_CERTIFICATE)||criterion.text==it.connectorCriterion())&&
        (it.kind!=GoalProofKind.PROJECT_FILE||criterion.text==it.projectFileCriterion())&&
        when(it.kind) {
            GoalProofKind.PROJECT_FILE_READ -> exactReadStepMatches(step,"read_project_file") && criterion.text==it.projectFileReadCriterion()
            GoalProofKind.PUBLIC_PAGE_READ -> exactReadStepMatches(step,"read_webpage") && criterion.text==it.publicPageReadCriterion()
            else -> true
        }&&
        (it.kind!=GoalProofKind.KAIRB_COMPLETED_COURSE||criterion.text==it.courseListCriterion())&&
            (it.kind!=GoalProofKind.BROWSER_PDF_SOURCE||criterion.text==it.browserPdfCriterion())&&
            (it.kind!=GoalProofKind.BROWSER_PLAYBACK_ENDED||criterion.text==it.playbackCriterion())&&
            (if(it.kind==GoalProofKind.PDF_EMAIL_DRAFT)goal?.let {work->GoalPdfEmail.draftDigest(work,it)} else goalOutcomeDigest(it))?.let {digest->digest==step.evidence.outcomeProof}==true
    }==true

private fun exactReadStepMatches(step:HarnessStep,tool:String):Boolean =
    step.tool==tool && step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied

private fun projectQuotePath(criterion:GoalCriterion,step:HarnessStep):String? {
    val target=criterion.proofTarget?:return null
    if(target.kind!=GoalProofKind.PROJECT_FILE_QUOTE || criterion.text!=target.projectFileQuoteCriterion() ||
        !exactReadStepMatches(step,"read_project_file"))return null
    val path=(step.arguments["path"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
    if(target.target!="." && !path.startsWith(target.target+"/"))return null
    val exact=runCatching {GoalProofTarget(GoalProofKind.PROJECT_FILE_READ,path).validate()}.getOrNull()?:return null
    if("offset" in step.arguments) {
        val expected=pagedProjectReadProof(step.arguments,step.evidence.progressDigest)?:return null
        return path.takeIf {step.evidence.outcomeProof==expected}
    }
    return path.takeIf {step.evidence.outcomeProof==goalOutcomeDigest(exact)}
}

private fun pagedProjectReadProof(arguments:JsonObject,progress:String?):String? =
    progress?.let {goalDigest("project-quote-page-v1\n"+goalCanonical(arguments)+"\n"+it)}

private fun publicReadQuoteProof(url:String,progress:String?):String? =
    progress?.takeIf {GoalPublicQuoteWitness.origin(url)!=null}
        ?.let {goalDigest("public-site-quote-v1\n$url\n$it")}

private fun reportedGoalSource(criterion:GoalCriterion,step:HarnessStep):String? {
    val target=criterion.proofTarget?:return null
    if(target.kind==GoalProofKind.PROJECT_FILE_QUOTE)return projectQuotePath(criterion,step)
    if(target.kind!=GoalProofKind.PUBLIC_SITE_QUOTE || criterion.text!=target.publicSiteQuoteCriterion() ||
        !exactReadStepMatches(step,"read_webpage"))return null
    val url=(step.arguments["url"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
    if(GoalPublicQuoteWitness.origin(url)!=target.target)return null
    val digest=publicReadQuoteProof(url,step.evidence.progressDigest)?:return null
    val exact=runCatching {GoalProofTarget(GoalProofKind.PUBLIC_PAGE_READ,url).validate()}.getOrNull()
    return url.takeIf {step.evidence.outcomeProof==digest ||
        exact!=null && step.evidence.outcomeProof==goalOutcomeDigest(exact)}
}

private fun projectQuoteReset(step:HarnessStep):Boolean =
    step.tool=="read_project_file" &&
        (step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied &&
            step.evidence.summary==PROJECT_FILE_VERSION_CHANGED ||
            step.arguments["offset"]==JsonPrimitive(0) && exactReadStepMatches(step,"read_project_file") &&
                step.evidence.outcomeProof!=null)

/** A reset or refusal to continue an old snapshot invalidates all earlier evidence for that path only. */
private fun currentProjectQuoteEntries(entries:List<GoalLedgerEntry>):List<GoalLedgerEntry> {
    val restarted=mutableSetOf<JsonElement>()
    return entries.asReversed().filter {entry->
        val step=entry.step
        if(step.tool!="read_project_file")return@filter false
        val path=step.arguments["path"]?:return@filter false
        if(path in restarted)return@filter false
        if(projectQuoteReset(step))restarted+=path
        exactReadStepMatches(step,"read_project_file")
    }
}

private fun currentReportedSourceEntries(entries:List<GoalLedgerEntry>):List<GoalLedgerEntry> {
    val project=currentProjectQuoteEntries(entries).toSet()
    return entries.asReversed().filter {it in project || exactReadStepMatches(it.step,"read_webpage")}
}

/** Only the delivered answer can establish that the read was reported. The model cannot mark it via verify_goal_criterion. */
internal fun reconcileReportedGoalSources(request:QueuedChatRequest,goal:GoalDefinition,answer:String):GoalDefinition {
    if(goal.status!=GoalStatus.ACTIVE || request.goalSegment==null ||
        request.goal?.let {sameGoalWork(it,goal)}!=true || goal.linkedRunIds.lastOrNull()!=request.runId)return goal
    if(goal.criteria.none {it.proofTarget?.isReportedSource==true &&
            it.status in setOf(GoalCriterionStatus.PENDING,GoalCriterionStatus.VERIFIED)})return goal
    val reportedLines=answer.lineSequence().map {it.trim().removePrefix("> ").trim()}.toSet()
    val reportedDigests=reportedLines.filter(GoalProjectQuoteWitness::isEligibleLine)
        .map {JsonPrimitive(goalDigest(it))}.toSet()
    val entries=currentReportedSourceEntries(completedGoalLedger(request))
    return goal.copy(criteria=goal.criteria.map {criterion->
        if(criterion.status !in setOf(GoalCriterionStatus.PENDING,GoalCriterionStatus.VERIFIED) ||
            criterion.proofTarget?.isReportedSource!=true)
            return@map criterion
        if(criterion.status==GoalCriterionStatus.VERIFIED && entries.any {entry->
                reportedGoalSource(criterion,entry.step)!=null &&
                    entry.step.evidence.auditId?.let {"tool-run:$it" in criterion.evidence}==true
            })return@map criterion
        val matched=entries.firstOrNull {entry->
            val path=reportedGoalSource(criterion,entry.step)?:return@firstOrNull false
            entry.step.evidence.auditId!=null && "`$path`" in answer &&
                matchesReportedSourceLine(request,entry,path,reportedLines,reportedDigests)
        }?:return@map criterion.copy(status=GoalCriterionStatus.PENDING,evidence=emptyList())
        criterion.copy(status=GoalCriterionStatus.VERIFIED,evidence=listOf("tool-run:${matched.step.evidence.auditId}"))
    })
}

private fun matchesReportedSourceLine(request:QueuedChatRequest,entry:GoalLedgerEntry,path:String,
    reportedLines:Set<String>,reportedDigests:Set<JsonPrimitive>):Boolean {
    val argumentsKey=goalDigest(entry.step.tool+":"+goalCanonical(entry.step.arguments))
    val observation=request.goalWorkObservations.asReversed().firstOrNull {value->
        val row=value.jsonObject
        row["sourceRunId"]==JsonPrimitive(entry.sourceRunId) && row["tool"]==JsonPrimitive(entry.step.tool) &&
            row["key"]==JsonPrimitive(argumentsKey)
    }?.jsonObject?:return false
    if(entry.step.tool=="read_webpage") {
        val witness=observation["publicQuote"] as? JsonObject?:return false
        return GoalProjectQuoteWitness.matches(witness,entry.step.evidence.progressDigest,reportedDigests)
    }
    (observation["projectQuote"] as? JsonObject)?.let {witness->
        return GoalProjectQuoteWitness.matches(witness,entry.step.evidence.progressDigest,reportedDigests)
    }
    if(observation["partial"]!=JsonPrimitive(false))return false
    val evidence=runCatching {Json.parseToJsonElement(observation.getValue("excerpt").jsonPrimitive.content).jsonObject}
        .getOrNull()?:return false
    val body=(evidence["text"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return false
    val digest=goalDigest(body)
    if(evidence["path"]!=JsonPrimitive(path) || evidence["truncated"]!=JsonPrimitive(false) ||
        evidence["sha256"]!=JsonPrimitive(digest) ||
        entry.step.evidence.progressDigest!=goalDigest(goalCanonical(JsonArray(listOf(JsonPrimitive(path),JsonPrimitive(digest),JsonPrimitive(false))))) ||
        ConversationPrivacy.matchKind(body)==ConversationPrivacy.MatchKind.CREDENTIAL)return false
    return body.lineSequence().any {line->
        val quote=line.trim()
        GoalProjectQuoteWitness.isEligibleLine(quote) && quote in reportedLines
    }
}

internal fun goalMilestoneKey(step:HarnessStep):String? =
    if(step.evidence.outcomeProof!=null) "proof:"+step.evidence.outcomeProof
    else if(step.tool in setOf(PcBrowserToolCatalog.OPEN,PcBrowserToolCatalog.ACTION) &&
        step.evidence.summary==com.user.localagent.compute.PC_DESTINATION_OBSERVED) goalProgressKey(step)
    else if(step.tool in setOf(AppBrowserToolCatalog.ACTION,PcBrowserToolCatalog.ACTION) &&
        step.evidence.summary==BrowserNavigationRule.VERIFIED_SUMMARY && BrowserNavigationRule.VERIFY in step.arguments) goalProgressKey(step)
    else if(step.tool in goalBrowserTools) null
    else if(
        step.tool in setOf(GoalProgressToolCatalog.UPDATE,"search_notes","read_project_file","list_calendar_events","search_web","search_shopping"))
        goalProgressKey(step)
    else null

internal fun goalCriterionEvidenceTool(tool:String):Boolean=tool in setOf("prepare_email","save_public_pdf","save_browser_pdf","write_project_file","read_project_file","read_webpage",PcBrowserToolCatalog.READ,"send_gmail_message","create_google_calendar_event")

internal fun goalCriterionEvidence(request:QueuedChatRequest,current:List<HarnessStep>):Map<String,HarnessStep> =
    (request.goalLedger.map {it.step}+current).mapNotNull {step->
        step.evidence.auditId?.takeIf {goalCriterionEvidenceTool(step.tool)&&step.evidence.outcomeProof!=null}?.let {it to step}
    }.toMap()

/** Reconcile only exact reads. A delivered answer can't prove a write or another criterion. */
internal fun reconcileExactReadCriteria(request:QueuedChatRequest,goal:GoalDefinition):GoalDefinition {
    if(goal.status!=GoalStatus.ACTIVE || request.goalSegment==null ||
        request.goal?.let {sameGoalWork(it,goal)}!=true || goal.linkedRunIds.lastOrNull()!=request.runId)return goal
    val pending=goal.criteria.filter {it.status==GoalCriterionStatus.PENDING &&
        it.proofTarget?.kind in setOf(GoalProofKind.PROJECT_FILE_READ,GoalProofKind.PUBLIC_PAGE_READ)}
    if(pending.isEmpty())return goal
    val audits=goalCriterionEvidence(request,request.previousSteps)
    val recovered=pending.mapNotNull {criterion->
        val id=audits.entries.lastOrNull {goalCriterionMatches(criterion,it.value,goal)}?.key?:return@mapNotNull null
        criterion.id to criterion.copy(status=GoalCriterionStatus.VERIFIED,evidence=listOf("tool-run:$id"))
    }.toMap()
    return if(recovered.isEmpty())goal else goal.copy(criteria=goal.criteria.map {recovered[it.id]?:it})
}

internal fun goalCompletionProofsMatch(request:QueuedChatRequest,goal:GoalDefinition):Boolean {
    if(!goal.completionReady)return false
    val audits=goalCriterionEvidence(request,request.previousSteps)
    val currentQuotes=if(goal.criteria.any {it.proofTarget?.isReportedSource==true})
        currentReportedSourceEntries(completedGoalLedger(request)).mapNotNull {it.step.evidence.auditId}.toSet()
    else emptySet()
    return goal.criteria.all {criterion->
        criterion.status==GoalCriterionStatus.USER_CONFIRMED||
            criterion.evidence.any {ref->audits[ref.removePrefix("tool-run:")]?.let {step->
                if(criterion.proofTarget?.isReportedSource==true)
                    criterion.status==GoalCriterionStatus.VERIFIED && ref.startsWith("tool-run:") &&
                        ref.removePrefix("tool-run:") in currentQuotes && reportedGoalSource(criterion,step)!=null
                else goalCriterionMatches(criterion,step,goal)
            }==true}
    }
}

internal fun goalCheckpointSummary(ledger:List<GoalLedgerEntry>,readFailuresOnly:Boolean=false):JsonArray=buildJsonArray {
    val entries=if(readFailuresOnly)ledger.filter { entry->
        ToolReadPolicy.isReadOnly(entry.step.tool)&&entry.step.evidence.state==VerificationState.FAILED&&entry.step.evidence.effectNotApplied
    }.takeLast(2) else ledger.takeLast(8)
    entries.forEach {entry->
        add(buildJsonObject {
            put("tool",entry.step.tool);put("state",entry.step.evidence.state.name)
            val summary=entry.step.evidence.summary
            if(!readFailuresOnly||summary.matches(Regex("[A-Z][A-Z0-9_]{0,71}")))put("summary",summary.take(100))
        })
    }
}

internal fun goalLedgerFits(ledger:List<GoalLedgerEntry>):Boolean=ledger.sumOf {it.json().toString().length+1}<=900_000

/**
 * A bounded negative cache of old observations. A collision can only deny a renewal.
 * The encrypted source rows remain authoritative for writes, completion and readback.
 */
internal class GoalObservationIndex private constructor(private val bits:java.util.BitSet) {
    private fun indices(value:String):IntArray {
        val digest=MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return IntArray(4) { i->
            val offset=i*2
            ((digest[offset].toInt() and 255) shl 8) or (digest[offset+1].toInt() and 255)
        }
    }

    fun add(value:String) { for(index in indices(value))bits.set(index) }
    fun contains(value:String):Boolean= !bits.isEmpty && indices(value).all(bits::get)
    fun encode():String="1."+java.util.Base64.getEncoder().encodeToString(bits.toByteArray())
    companion object {
        fun decode(encoded:String):GoalObservationIndex {
            if(encoded.isEmpty())return GoalObservationIndex(java.util.BitSet())
            require(encoded.length<=10_926 && encoded.startsWith("1."))
            val bytes=java.util.Base64.getDecoder().decode(encoded.substring(2))
            require(bytes.size<=8192)
            return GoalObservationIndex(java.util.BitSet.valueOf(bytes))
        }
    }
}

/** Older encrypted Room rows remain authoritative for replay checks and any compacted result. */
private fun goalLedgerPins(entries:List<GoalLedgerEntry>,goal:GoalDefinition):Set<GoalLedgerEntry> = buildSet {
    addAll(entries.asReversed().filter {projectQuoteReset(it.step)}.distinctBy {it.step.arguments["path"]})
    for(criterion in goal.criteria) {
        if(criterion.status==GoalCriterionStatus.USER_CONFIRMED)continue
        add(entries.lastOrNull {entry->
            val step=entry.step
            val audit=step.evidence.auditId
            audit!=null && step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied &&
                (criterion.status!=GoalCriterionStatus.VERIFIED||criterion.evidence.any {it.removePrefix("tool-run:")==audit}) &&
                (goalCriterionMatches(criterion,step,goal) ||
                    criterion.status==GoalCriterionStatus.VERIFIED && reportedGoalSource(criterion,step)!=null)
        }?:continue)
    }
    // Preserve the repair sequence while a rejected patch remains in the live ledger.
    val rejectedNotes=entries.filter {it.step.tool=="patch_note"&&it.step.evidence.state!=VerificationState.VERIFIED}
        .map {it.step.arguments["scope"] to it.step.arguments["id"]}.toSet()
    addAll(entries.filter {it.step.tool=="patch_note" && (it.step.arguments["scope"] to it.step.arguments["id"]) in rejectedNotes})
}

private fun archiveGoalStep(step:HarnessStep,archived:GoalObservationIndex) {
    goalMilestoneKey(step)?.let(archived::add)
    goalRepeatedReadKey(step)?.let(archived::add)
    completedMediaWaitKey(step)?.let(archived::add)
}

private fun goalStepCanStayInSource(step:HarnessStep):Boolean =
    step.evidence.state==VerificationState.VERIFIED && !PreparedHandoff.pendingEffect(step)

/** Keep recent steps and live proofs. Completed, redundant results remain in their original Room rows. */
internal fun compactGoalLedger(entries:List<GoalLedgerEntry>,archived:GoalObservationIndex,goal:GoalDefinition):List<GoalLedgerEntry>? {
    fun fits(items:List<GoalLedgerEntry>)=items.size<GoalSegmentBinding.MAX_LEDGER_ENTRIES && goalLedgerFits(items)
    if(fits(entries))return entries
    val latestBrowserRead=entries.lastOrNull { it.step.tool in goalArtifactBrowserReads && it.step.evidence.state==VerificationState.VERIFIED }
    val tailStart=(entries.size-WorkSegments.STEP_BUDGET).coerceAtLeast(0)
    val legacy=entries.filterIndexed {index,entry->
        val step=entry.step
        index>=tailStart || entry===latestBrowserRead || step.evidence.outcomeProof!=null || projectQuoteReset(step) ||
            !ToolReadPolicy.isReadOnly(step.tool) && (step.evidence.state!=VerificationState.VERIFIED || step.tool=="patch_note")
    }
    val retained=if(fits(legacy))legacy else {
        val pins=goalLedgerPins(entries,goal)
        entries.filterIndexed {index,entry->
            index>=tailStart||entry===latestBrowserRead||entry in pins||!goalStepCanStayInSource(entry.step)
        }.takeIf(::fits)?:return null
    }
    val retainedSet=retained.toHashSet()
    entries.filterNot {it in retainedSet}.forEach {archiveGoalStep(it.step,archived)}
    return retained
}

internal fun goalUnverifiedEffect(step:HarnessStep):Boolean=
    step.evidence.state==VerificationState.UNVERIFIED&&!step.evidence.effectNotApplied

internal fun goalUncertainFailure(step:HarnessStep):Boolean=step.evidence.state==VerificationState.FAILED&&
    !ToolReadPolicy.isReadOnly(step.tool)&&!step.evidence.effectNotApplied
internal fun goalWorkDigest(goal:GoalDefinition):String=goalDigest(buildJsonObject {
    put("id",goal.id);put("threadId",goal.threadId);put("projectId",goal.projectId);put("outcome",goal.outcome)
    put("constraints",JsonArray(goal.constraints.map(::JsonPrimitive)))
    put("criteria",buildJsonArray {goal.criteria.forEach {add(buildJsonObject {put("id",it.id);put("text",it.text)
        it.proofTarget?.let { proof->put("proof",buildJsonObject {put("kind",proof.kind.name);put("target",proof.target)}) }})}})
}.toString())

/** Computed by the host from the actual executor result of a verified read-only tool; null for anything else. */
internal fun goalObservationDigest(call:ToolCall,result:ToolResult):String? =
    if(ToolReadPolicy.isReadOnly(call.name)&&result.success&&result.verification==VerificationState.VERIFIED&&result.id==call.id)
        observedGoalProgress(call,result)?.take(16) else null


/** A changing verified read may clear stagnation. Only milestones can renew a spent phase. */
internal fun goalRepeatedReadKey(step:HarnessStep):String? {
    if(step.tool in goalBrowserTools || !progressRelevant(step.tool) || step.tool==GoalProgressToolCatalog.UPDATE)return null
    val digest=step.evidence.observationDigest?:return null
    return "read:"+goalDigest(step.tool+":"+goalCanonical(step.arguments))+":"+digest
}

/** All states and positions are retained; no deduplication can erase an uncertain effect. */
internal fun mediaWaitItem(step:HarnessStep):String? {
    if(step.tool!=GoalWaitToolCatalog.WAIT||step.evidence.state!=VerificationState.VERIFIED||
        step.evidence.effectNotApplied)return null
    val condition=step.arguments["condition"] as? JsonObject?:return null
    if(condition["kind"]!=JsonPrimitive("media_end"))return null
    return (condition["ledgerItemId"] as? JsonPrimitive)?.takeIf {it.isString}?.content
}
private fun mediaWaitDigest(item:String)=goalDigest("goal-media-ended-v1\n$item")
internal fun completedMediaWaitKey(step:HarnessStep):String? =
    mediaWaitItem(step)?.takeIf {step.evidence.progressDigest==mediaWaitDigest(it)}?.let {"media-ended-v1:$it"}

internal fun completedGoalLedger(request:QueuedChatRequest,contextJson:String=request.toJson()):List<GoalLedgerEntry> {
    val wake=(Json.parseToJsonElement(contextJson).jsonObject["hostGoalWake"] as? JsonObject)?.get("event")
    val steps=request.previousSteps.drop(request.goalReadbackSeedCount)
    val ledger=request.goalLedger+steps.mapIndexed {index,step->
        val item=if(index==steps.lastIndex&&wake==JsonPrimitive(WakeEvent.MEDIA_ENDED.name))mediaWaitItem(step)else null
        GoalLedgerEntry(request.runId,index,if(item==null)step else
            HarnessStep(step.tool,step.arguments,step.evidence.copy(progressDigest=mediaWaitDigest(item))))
    }
    check(ledger.map {it.sourceRunId to it.stepIndex}.distinct().size==ledger.size)
    return ledger
}

/** A fresh explicit start/resume preserves the complete host ledger, including safe failures. */
internal fun collectGoalLedger(goal:GoalDefinition,sources:List<GoalRunEvidenceSource>,workspaceBinding:String,scopeKey:String,
    ownerReplyTo:String?=null,renewBudget:Boolean=false):List<GoalLedgerEntry> {
    val entries=linkedMapOf<Pair<String,Int>,GoalLedgerEntry>()
    val checkpoints=sources.associate {it.runId to QueuedChatRequest.fromJson(it.contextJson)}
    val successors=checkpoints.values.groupBy {it.goalOwnerReplyParentId?:it.goalSegment?.parentRunId}
    val assessments=checkpoints.mapValues {(_,request)->assessGoalReadback(request,scopeKey)}
    val settled=mutableSetOf<String>()
    for(source in sources.asReversed()) {
        val request=checkpoints.getValue(source.runId)
        val assessment=assessments.getValue(source.runId)
        if(assessment.blockers.isNotEmpty())continue
        if(assessment.pending.isEmpty()||GoalReadbackSeed.from(request,assessment)?.let {seed->
            val digest=goalDigest(source.contextJson)
            successors[source.runId].orEmpty().any {next->
                next.runId in settled&&(next.goalOwnerReplyParentDigest?:next.goalSegment?.parentCheckpointDigest)==digest&&
                    seed.tracksSameMutations(next)
            }
        }==true)settled+=source.runId
    }
    val mediaOrigins=sources.mapNotNull {source->
        val request=checkpoints.getValue(source.runId)
        val index=request.previousSteps.size-request.goalReadbackSeedCount-1
        val step=request.previousSteps.lastOrNull()?.takeIf {index>=0}?:return@mapNotNull null
        val item=mediaWaitItem(step)?:return@mapNotNull null
        val wake=Json.parseToJsonElement(source.contextJson).jsonObject["hostGoalWake"] as? JsonObject
        if(wake?.get("event")!=JsonPrimitive(WakeEvent.MEDIA_ENDED.name))return@mapNotNull null
        GoalLedgerEntry(source.runId,index,HarnessStep(step.tool,step.arguments,
            step.evidence.copy(progressDigest=mediaWaitDigest(item))))
    }.associateBy {it.sourceRunId to it.stepIndex}
    for(source in sources) {
        check(source.runId in goal.linkedRunIds&&source.threadId==goal.threadId&&source.projectId==goal.projectId)
        check(source.status !in setOf("queued","running","waiting_approval"))
        val request=checkpoints.getValue(source.runId)
        check(request.runId==source.runId&&request.threadId==source.threadId&&request.projectId==source.projectId&&request.goal?.id==goal.id)
        val all=completedGoalLedger(request,source.contextJson)
        check(all.none {goalUnverifiedEffect(it.step)||PreparedHandoff.pendingEffect(it.step)||
            goalUncertainFailure(it.step)}){"목표의 미확인 효과·실패·외부 확인 대기를 버리고 새 실행을 예약하지 않았습니다."}
        val captured=checkNotNull(request.goal)
        if(captured.outcome!=goal.outcome||captured.constraints!=goal.constraints)continue
        check(request.allowTools&&request.mode in setOf("act","debug")&&request.workspaceBinding==workspaceBinding)
        request.goalSegment?.let {check(it.scopeKey==scopeKey)}
        val assessment=assessments.getValue(source.runId)
        val answeredPending=source.runId==ownerReplyTo&&GoalReadbackSeed.from(request,assessment)!=null
        check(source.runId in settled||answeredPending){"이전 목표 구간의 실제 변경·재조회 근거를 확인한 뒤 이어갈 수 있습니다."}
        for(raw in all) {
            val key=raw.sourceRunId to raw.stepIndex
            val origin=mediaOrigins[key]
            val entry=if(origin!=null&&raw.step.evidence.progressDigest==null&&
                raw.json()==GoalLedgerEntry(raw.sourceRunId,raw.stepIndex,
                    HarnessStep(origin.step.tool,origin.step.arguments,origin.step.evidence.copy(progressDigest=null))).json()) origin else raw
            val previous=entries[key]
            check(previous==null||previous.json()==entry.json()){"동일 실행 위치의 목표 검증 기록이 변경되었습니다."}
            entries[key]=entry
        }
    }
    val phase=checkpoints.values.lastOrNull()?.goalSegment
    val base=maxOf(phase?.phaseStartCalls?:0,phase?.budgetBaseToolCalls?:0)
    if(!renewBudget && entries.size-base>GoalSegmentBinding.PHASE_TOOL_CALLS)
        throw GoalAutopilotPaused(GoalAutopilotPauseReason.TOOL_BUDGET)
    return entries.values.toList()
}

/** An explicit renewal drops only old verified reads; original rows guard any later replay. */
internal fun goalLedgerForRenewedWindow(ledger:List<GoalLedgerEntry>,archive:GoalObservationIndex=GoalObservationIndex.decode(""),goal:GoalDefinition):List<GoalLedgerEntry> {
    val target=GoalSegmentBinding.PHASE_TOOL_CALLS-WorkSegments.STEP_BUDGET
    var excess=ledger.size-target
    val kept=ledger.filter {entry->
        val step=entry.step
        val drop=excess>0 && ToolReadPolicy.isReadOnly(step.tool) && step.evidence.state==VerificationState.VERIFIED &&
            step.evidence.outcomeProof==null && step.tool !in goalArtifactBrowserReads && !PreparedHandoff.pendingEffect(step)
        if(drop) {
            excess--
            goalMilestoneKey(step)?.let(archive::add)
            goalRepeatedReadKey(step)?.let(archive::add)
            completedMediaWaitKey(step)?.let(archive::add)
        }
        !drop
    }
    if(kept.size<GoalSegmentBinding.PHASE_TOOL_CALLS&&goalLedgerFits(kept))return kept
    val pins=goalLedgerPins(ledger,goal)
    val latestRead=ledger.lastOrNull {it.step.tool in goalArtifactBrowserReads&&goalStepCanStayInSource(it.step)}
    val compact=kept.filterIndexed {index,entry->
        index>=kept.size-WorkSegments.STEP_BUDGET || entry in pins || entry===latestRead || !goalStepCanStayInSource(entry.step)
    }
    if(compact.size>=GoalSegmentBinding.PHASE_TOOL_CALLS||!goalLedgerFits(compact))
        throw GoalAutopilotPaused(GoalAutopilotPauseReason.TOOL_BUDGET)
    val compactSet=compact.toHashSet()
    kept.filterNot {it in compactSet}.forEach {archiveGoalStep(it.step,archive)}
    return compact
}

/** Checks original Room rows during the same scope/cancellation check as a live write. */
internal class ArchivedGoalWriteGuard(
    private val current:QueuedChatRequest,task:TaskGoal,private val proposed:ToolCall,
) {
    private val visible=current.goalLedger.mapTo(hashSetOf()) {it.sourceRunId to it.stepIndex}
    private val goal=checkNotNull(current.goal)
    private val taskGoal=TaskGoal(task.ownerRequest,task.successCriteria,WorkSegments.STEP_BUDGET,task.requiredTools,task.requiredArtifactFormats)
    private var count=0

    fun inspect(source:QueuedChatRequest) {
        val prior=checkNotNull(source.goal)
        if(prior.outcome!=goal.outcome||prior.constraints!=goal.constraints)return
        requireSameGoalAuthority(source,current)
        for((index,step) in source.previousSteps.drop(source.goalReadbackSeedCount).withIndex()) {
            if((source.runId to index) in visible)continue
            count=Math.incrementExact(count)
            check(!goalUncertainFailure(step)&&!goalUnverifiedEffect(step)&&!PreparedHandoff.pendingEffect(step))
            if(!ToolReadPolicy.isReadOnly(step.tool)) {
                val decision=TaskHarness.beforeStep(taskGoal,listOf(step),proposed)
                check(decision !is HarnessDecision.Stop){(decision as HarnessDecision.Stop).reason}
            }
        }
    }

    fun finish() {
        check(count==current.goalSegment?.archivedCalls){"이전 작업 기록을 모두 확인할 수 없어 변경 전에 멈췄어요."}
    }
}

/** Called in addition to the current segment's normal typed/scope/consent/harness fences. */
internal fun requireGoalLedgerAllowsCall(request:QueuedChatRequest,taskGoal:TaskGoal,call:ToolCall,currentSteps:List<HarnessStep>) {
    if(request.goalSegment==null)return
    check(currentSteps.size<=WorkSegments.STEP_BUDGET)
    check(goalToolRoom(request.goalSegment,currentSteps.size-request.goalReadbackSeedCount)>0){"목표의 누적 도구 예산에 도달했습니다."}
    val steps=request.goalLedger.map {it.step}
    check(steps.none {PreparedHandoff.pendingEffect(it)||goalUnverifiedEffect(it)||
        goalUncertainFailure(it)}){"이전 목표 구간의 실패·불확실한 효과·외부 확인 대기를 먼저 해결해야 합니다."}
    if(ToolReadPolicy.isReadOnly(call.name))return
    // Keep the existing duplicate/recovery semantics without spending this segment's 18-step budget
    // on a historical ledger. Every old effect is checked; no six-entry tail is silently dropped.
    val ledgerGoal=TaskGoal(taskGoal.ownerRequest,taskGoal.successCriteria,WorkSegments.STEP_BUDGET,taskGoal.requiredTools,taskGoal.requiredArtifactFormats)
    for(chunk in steps.filterNot {ToolReadPolicy.isReadOnly(it.tool)}.chunked(WorkSegments.STEP_BUDGET-1)) {
        val decision=TaskHarness.beforeStep(ledgerGoal,chunk,call)
        check(decision !is HarnessDecision.Stop){(decision as HarnessDecision.Stop).reason}
    }
}

/** Host Room run metadata and its encrypted context, never a user message or imported document. */
internal data class GoalRunEvidenceSource(val runId:String,val threadId:String,val projectId:String?,val status:String,val contextJson:String,
    val startedAt:Long?=null,val finishedAt:Long?=null)

internal fun sameGoalWork(left:GoalDefinition,right:GoalDefinition):Boolean =
    left.id==right.id&&left.threadId==right.threadId&&left.projectId==right.projectId&&
        left.outcome==right.outcome&&left.constraints==right.constraints&&
        left.criteria.map {Triple(it.id,it.text,it.proofTarget)}==right.criteria.map {Triple(it.id,it.text,it.proofTarget)}

/** Only same-work, same-scope host-verified steps can suppress a repeated write. */
internal fun inheritVerifiedGoalSteps(goal:GoalDefinition,sources:List<GoalRunEvidenceSource>,workspaceBinding:String):List<HarnessStep> =
    inheritVerifiedGoalEvidence(goal,sources,workspaceBinding).steps

internal data class GoalReadbackTransfer(val request:QueuedChatRequest,val indexMap:Map<Int,Int>)
internal data class InheritedGoalEvidence(val steps:List<HarnessStep>,val transfers:List<GoalReadbackTransfer>) {
    fun readbacks(context:RequiredReadbackObligations.Context):RequiredReadbackObligations.State? =
        RequiredReadbackObligations.merge(transfers.mapNotNull { transfer->
            val request=transfer.request
            request.readbackObligations?.let { state->
                val from=RequiredReadbackObligations.Context(request.runId,request.threadId,request.projectId,context.scopeKey,request.workspaceBinding)
                RequiredReadbackObligations.carry(state,from,context,request.previousSteps,steps,transfer.indexMap)
            }
        },context)
}

/** Produces the index mapping while applying the existing scope/work/link guards, never by receipt inference. */
internal fun inheritVerifiedGoalEvidence(goal:GoalDefinition,sources:List<GoalRunEvidenceSource>,workspaceBinding:String):InheritedGoalEvidence {
    goal.validate()
    val result=mutableListOf<HarnessStep>()
    val transfers=mutableListOf<GoalReadbackTransfer>()
    for(source in sources){
        if(source.runId !in goal.linkedRunIds||source.threadId!=goal.threadId||source.projectId!=goal.projectId)continue
        // Linked, same-thread/project host context must not disappear after a malformed checkpoint.
        // Dropping it would discard duplicate-write guards along with the missing readback proof.
        val request=QueuedChatRequest.fromJson(source.contextJson)
        val previousGoal=request.goal?:continue
        if(request.runId!=source.runId||request.threadId!=source.threadId||request.projectId!=source.projectId||
            !request.allowTools||request.mode !in setOf("act","debug")||!sameGoalWork(goal,previousGoal))continue
        check(source.status !in setOf("queued","running")){"같은 목표의 실행이 아직 대기·진행 중입니다. 완료하거나 중지한 뒤 다시 추진해주세요."}
        val indexMap=linkedMapOf<Int,Int>()
        for((oldIndex,step) in request.previousSteps.withIndex()){
            if(step.evidence.state!=VerificationState.VERIFIED||step.tool in SkillToolCatalog.names||step.tool in GoalToolCatalog.names)continue
            if(step.tool in setOf("list_project_files","read_project_file","write_project_file")+ProjectStorageToolCatalog.names&&request.workspaceBinding!=workspaceBinding)continue
            val call=runCatching {ToolRegistry.validate(ToolCall("goal-evidence",step.tool,step.arguments))}.getOrNull()?:continue
            if(result.none {it.tool==call.name&&it.arguments==call.arguments})result+=HarnessStep(call,
                StepEvidence(call.name,VerificationState.VERIFIED,"이전 동일 목표 실행에서 검증됨 · 전체 목표 완료를 뜻하지 않음 · "+step.evidence.summary.safeHead(3800)))
            indexMap[oldIndex]=result.indexOfFirst {it.tool==call.name&&it.arguments==call.arguments}
        }
        transfers+=GoalReadbackTransfer(request,indexMap.toMap())
    }
    check(result.size<=6){"같은 목표의 이전 검증 단계가 실행 예산을 넘습니다. 기존 결과를 확인하고 남은 목표를 나누어 추진해주세요. 검증 근거를 버리고 작업을 반복하지 않았습니다."}
    return InheritedGoalEvidence(result.toList(),transfers.toList())
}
