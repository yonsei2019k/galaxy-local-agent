package com.user.localagent

import com.user.localagent.compute.PC_FORM_DRAFT_OBSERVED
import com.user.localagent.compute.respondentFormId
import com.user.localagent.core.AppBrowserToolCatalog
import com.user.localagent.core.GoalToolCatalog
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.PcBrowserToolCatalog
import com.user.localagent.core.SkillToolCatalog
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import com.user.localagent.core.connections.ConnectionCatalog
import com.user.localagent.externalagent.PhoneAgentExecution
import kotlinx.serialization.json.*
import java.net.URI

internal const val FORM_OWNER_INPUT="form_owner_input"
private val PUBLIC_FORM_CONTEXT_READS=setOf("read_webpage","search_web")
internal const val FORM_DRAFT_RECHECK="FORM_DRAFT_RECHECK"
internal const val FORM_DRAFT_RECHECK_GUIDANCE="현재 화면을 다시 읽고 원래 설문을 확인한 뒤 이어가세요."

private fun verifiedDraftSnapshot(result:ToolResult,formId:String):String? {
    if(!result.success||result.effectNotApplied||result.verification!=VerificationState.VERIFIED)return null
    val page=runCatching {Json.parseToJsonElement(result.content) as? JsonObject}.getOrNull()?:return null
    if(page["respondentDraft"]!=JsonPrimitive(true)||page["loginRequired"]!=JsonPrimitive(false)||
        page["blocked"]==JsonPrimitive(true)||page["externalHandoffBlocked"]==JsonPrimitive(true)||"error" in page||
        respondentFormId((page["url"] as? JsonPrimitive)?.contentOrNull)!=formId)return null
    return (page["snapshotId"] as? JsonPrimitive)?.takeIf {it.isString}?.content?.takeIf {it.isNotBlank()}
}

/** The stored work key lets a read recover the original form. A reply cannot switch browsers or use old controls. */
internal fun mayContinueForm(formId:String,observations:List<ObservedToolOutcome>,call:ToolCall):Boolean {
    if(call.name==PcBrowserToolCatalog.READ)return call.arguments.isEmpty()
    if(call.name==PcBrowserToolCatalog.OPEN||call.name in AppBrowserToolCatalog.names)return false
    val initialRead=observations.any {it.call.name==PcBrowserToolCatalog.READ&&verifiedDraftSnapshot(it.result,formId)!=null}
    if(!initialRead)return false
    if(call.name!=PcBrowserToolCatalog.ACTION)return true
    val latest=observations.lastOrNull {it.call.name in PcBrowserToolCatalog.names}?:return false
    val snapshot=verifiedDraftSnapshot(latest.result,formId)?:return false
    return call.arguments["snapshotId"]==JsonPrimitive(snapshot)
}

/** Only revisit the original public entry URL. Edit-response or prefilled links must
 * not silently turn into a different blank response after an expired browser session. */
internal fun formReopenUrl(root:QueuedChatRequest,formId:String):String? {
    val entries=root.previousSteps.filter {it.tool==PcBrowserToolCatalog.OPEN}
    val urls=entries.map {open->
        if(open.evidence.state!=VerificationState.VERIFIED||open.evidence.effectNotApplied)return null
        (open.arguments["url"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
    }
    val url=urls.distinct().singleOrNull()?:return null
    val uri=runCatching {URI(url)}.getOrNull()?:return null
    if(uri.scheme!="https"||uri.port !in setOf(-1,443)||uri.rawUserInfo!=null||uri.rawFragment!=null||
        uri.rawQuery!=null&&!Regex("usp=[A-Za-z0-9_-]+").matches(uri.rawQuery))return null
    return url.takeIf {uri.host=="forms.gle"&&Regex("/[A-Za-z0-9_-]+").matches(uri.rawPath)||
        respondentFormId(url)==formId&&uri.rawPath.endsWith("/viewform")}
}

/** A respondent draft can wait for an answer. Final submissions, unobserved clicks and
 * unrelated work cannot create this checkpoint. Bind every server receipt to local execution. */
internal fun resumableFormId(evidence:JsonObject,actual:Collection<PhoneAgentExecution>):String? {
    if(actual.isEmpty()||listOf("pcCalls","unresolvedCalls","preparedCalls").any {
            (evidence[it] as? JsonArray)?.isEmpty()!=true
        })return null
    val rows=evidence["phoneCalls"] as? JsonArray?:return null
    if(rows.size!=actual.size)return null
    val receipts=rows.map {it as? JsonObject?:return null}.associateBy {(it["callId"] as? JsonPrimitive)?.content}
    var form:String?=null
    var currentDraftObserved=false
    for(exec in actual.sortedBy {it.proposal.sequence}) {
        val p=exec.proposal
        val row=receipts[p.callId]?:return null
        val result=exec.result
        if(evidence["parentRunId"]!=JsonPrimitive(exec.parentRunId) || evidence["projectBinding"]!=JsonPrimitive(exec.projectBinding) ||
            evidence["authorityRevision"]!=JsonPrimitive(exec.authorityRevision) || row["state"]!=JsonPrimitive("COMPLETED")||row["tool"]!=JsonPrimitive(p.tool)||
            row["sequence"]!=JsonPrimitive(p.sequence)||exec.withheldFromCloud||result.id!=p.callId)return null
        // The worker rejects an expired work session before reaching the browser.
        // Require another verified draft and retain the identity of any earlier draft.
        if(p.tool in setOf(PcBrowserToolCatalog.READ,PcBrowserToolCatalog.ACTION)&&!result.success&&result.effectNotApplied&&
            result.verification==VerificationState.FAILED&&runCatching {
                Json.parseToJsonElement(result.content).jsonObject["error"]==JsonPrimitive("BROWSER_WORK_SESSION_GONE")
            }.getOrDefault(false)){
            currentDraftObserved=false
            continue
        }
        if(p.tool in PcBrowserToolCatalog.names&&!result.success&&result.effectNotApplied&&
            result.verification==VerificationState.FAILED&&result.verificationSummary==FORM_DRAFT_RECHECK){
            currentDraftObserved=false
            continue
        }
        // A public lookup can supply background or fail without changing the browser draft.
        if(p.tool in PUBLIC_FORM_CONTEXT_READS&&!result.success&&
            result.verification==VerificationState.FAILED&&result.effectNotApplied)continue
        if(!result.success||result.verification!=VerificationState.VERIFIED||result.effectNotApplied)return null
        // These reads can supply context without changing the survey or the goal.
        if(p.tool in SkillToolCatalog.names || p.tool in GoalToolCatalog.contextReadNames ||
            p.tool in PUBLIC_FORM_CONTEXT_READS ||
            ConnectionCatalog.tools[p.tool]?.writes==false)continue
        if(p.tool!=PcBrowserToolCatalog.READ&&p.tool!=PcBrowserToolCatalog.OPEN&&
            !(p.tool==PcBrowserToolCatalog.ACTION&&(result.verificationSummary==PC_FORM_DRAFT_OBSERVED||
                p.arguments["action"]==JsonPrimitive("scroll"))))return null
        val page=runCatching {Json.parseToJsonElement(result.content) as? JsonObject}.getOrNull()?:return null
        val id=respondentFormId((page["url"] as? JsonPrimitive)?.contentOrNull)?:return null
        if(page["respondentDraft"]!=JsonPrimitive(true)||page["loginRequired"]!=JsonPrimitive(false)||
            page["externalHandoffBlocked"]==JsonPrimitive(true)||page["blocked"]==JsonPrimitive(true)||page.containsKey("error")||
            (page["snapshotId"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()||form!=null&&id!=form)return null
        form=id
        currentDraftObserved=true
    }
    return form.takeIf { currentDraftObserved }
}
