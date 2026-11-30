package com.user.localagent

import com.user.localagent.compute.BrowserAgentTools
import com.user.localagent.core.HarnessStep
import com.user.localagent.core.AppBrowserToolCatalog
import com.user.localagent.core.PcBrowserToolCatalog
import com.user.localagent.core.BrowserNavigationRule
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.compute.PC_DESTINATION_OBSERVED
import com.user.localagent.compute.PC_STALE_ACTION_READBACK
import com.user.localagent.core.ToolReadPolicy
import com.user.localagent.core.VerificationState
import com.user.localagent.core.ToolResult
import com.user.localagent.data.ChatRunRecord
import com.user.localagent.integrations.BrowserLoginRoutes
import java.util.UUID
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal object BrowserAuthContinuation {
    const val PENDING_SOURCE="hostPendingBrowserAuthSource"
    const val OWNER_CANCELLED="browser_auth_cancelled"

    fun matchesHandoff(current:String?,expected:String,confirmedInCurrentWork:Boolean):Boolean =
        current==expected||current==null&&confirmedInCurrentWork

    fun canCancel(expected:ChatRunRecord,latest:ChatRunRecord):Boolean =
        expected.id==latest.id&&expected.threadId==latest.threadId&&expected.branchId==latest.branchId&&
            expected.projectId==latest.projectId&&expected.threadRevision==latest.threadRevision&&
            expected.projectRevision==latest.projectRevision&&
            (expected.status=="running"&&latest.status=="running"||
                (expected.status=="running"||expected.status=="paused"&&expected.errorCode=="waiting_browser_auth")&&
                    latest.status=="paused"&&latest.errorCode=="waiting_browser_auth")

    /** A retry keeps the original host handoff even if its immediate parent only saw a timeout. */
    suspend fun source(request:QueuedChatRequest,load:suspend(String)->ChatRunRecord?):ChatRunRecord? {
        val direct=request.browserAuthParentRunId
        val id=direct?:request.goalSegment?.parentRunId?:return null
        fun matches(row:ChatRunRecord)=row.threadId==request.threadId&&row.branchId==request.branchId&&row.projectId==request.projectId
        val parent=checkNotNull(load(id))
        check(matches(parent))
        val parentJson=Json.parseToJsonElement(parent.contextJson).jsonObject
        val wake=(parentJson["hostGoalWake"] as? kotlinx.serialization.json.JsonObject)?.get("event")
        val source=when {
            direct!=null||wake==JsonPrimitive("OWNER_AUTH_DONE")->parent
            else->{
                val inherited=(parentJson[PENDING_SOURCE] as? JsonPrimitive)?.content?:return null
                checkNotNull(load(inherited))
            }
        }
        val original=QueuedChatRequest.fromJson(source.contextJson)
        check(matches(source)&&source.id==original.runId&&pcBrowserWorkKey(original)==pcBrowserWorkKey(request)&&
            original.capturedPcRevision==request.capturedPcRevision&&original.externalAgentRevision==request.externalAgentRevision)
        check(readAfterAuth(original.previousSteps.lastOrNull())!=null)
        return source
    }
    fun readAfterAuth(step:HarnessStep?):String? {
        if(step==null||step.evidence.state!=VerificationState.FAILED||!step.evidence.effectNotApplied||
            step.evidence.summary!=BrowserAgentTools.PHONE_AUTH_REQUIRED)return null
        return when(step.tool){
            "open_pc_browser_page","read_pc_browser_page"->"read_pc_browser_page"
            "open_app_browser_page","read_app_browser_page"->"read_app_browser_page"
            else->null
        }
    }

    fun verifiedPage(result:ToolResult):Boolean {
        if(!result.success||result.verification!=VerificationState.VERIFIED)return false
        val data=runCatching{Json.parseToJsonElement(result.content).jsonObject}.getOrNull()?:return false
        return verifiedPage(data)
    }

    fun verifiedPage(data:kotlinx.serialization.json.JsonObject):Boolean {
        val snapshot=data["snapshotId"] as? JsonPrimitive ?:return false
        return snapshot.isString&&snapshot.content.isNotBlank()&&data["loginRequired"]==JsonPrimitive(false)&&
            data["blocked"]!=JsonPrimitive(true)&&data["externalHandoffBlocked"]!=JsonPrimitive(true)
    }

    fun readFailureNotice(result:ToolResult):String {
        val code=runCatching{(Json.parseToJsonElement(result.content).jsonObject["error"] as? JsonPrimitive)?.content}.getOrNull()
        return when(code){
            "TLS_ERROR"->"로그인 뒤 보안 연결이 끊김"
            "PAGE_TIMEOUT","PAGE_UNREACHABLE","HTTP_ERROR"->"로그인 뒤 사이트가 답하지 않음"
            "OWNER_LOGIN_PAGE_CHANGED","BROWSER_WORK_SESSION_GONE"->"로그인한 탭이 닫혔거나 다른 사이트로 바뀜"
            else->"로그인 뒤 이어갈 화면을 못 찾음"
        }
    }
    val reopenablePauses=setOf("browser_auth_on_phone","waiting_browser_auth","browser_auth_resume_expired",
        "browser_auth_resume_unavailable")
    fun childId(parent:String):String = UUID.nameUUIDFromBytes("ziphap-browser-auth:$parent".toByteArray(Charsets.UTF_8)).toString()

    fun allowsOrdinaryHandoff(request:QueuedChatRequest):Boolean = request.goal==null&&request.officeStage==null&&
        request.scheduledReadTool==null&&request.continuation==null&&request.attachments.isEmpty()&&
        request.allowExternalAgent&&request.mode=="act"

    fun child(original:QueuedChatRequest,queueOrder:Long):QueuedChatRequest = original.copy(
        runId=childId(original.runId),queueOrder=queueOrder,previousSteps=emptyList(),readbackObligations=null,
        browserAuthParentRunId=original.runId,
        browserWorkRootRunId=original.browserWorkRootRunId?:original.browserAuthParentRunId)

    const val NAVER_RETURN_PAGE_KEY = "hostNaverAuthReturnPage"
    const val PC_LOGIN_ORIGIN_KEY = "hostPairedBrowserLoginOrigin"
    const val PC_LOGIN_TASK_PAGE_KEY = "hostPairedBrowserTaskPage"
    data class ReopenPage(val url:String,val naver:Boolean,val taskUrl:String?=null)

    fun reopenPage(contextJson:String):ReopenPage? {
        val steps=QueuedChatRequest.fromJson(contextJson).previousSteps
        if(!safeSteps(steps))return null
        val action=steps.last()
        val originalUrl=(action.arguments["url"] as? JsonPrimitive)?.content
        val saved=(Json.parseToJsonElement(contextJson).jsonObject[NAVER_RETURN_PAGE_KEY] as? JsonPrimitive)?.content
        val taskUrl=when(action.tool){
            "open_app_browser_page"->BrowserLoginRoutes.naverTaskPage(originalUrl)
            "read_app_browser_page"->BrowserLoginRoutes.naverTaskPage(saved)
            else->null
        }
        val loginStart=BrowserLoginRoutes.naverReturnPage(taskUrl)
        if(loginStart!=null)return ReopenPage(loginStart,true,taskUrl?.takeUnless{it==loginStart})
        return ownerLoginPage(steps)?.let { ReopenPage(it,false) }
    }

    fun canReopenLogin(contextJson:String):Boolean =
        (safeSteps(QueuedChatRequest.fromJson(contextJson).previousSteps)&&pcLoginOrigin(contextJson)!=null)||reopenPage(contextJson)!=null

    fun pcLoginOrigin(contextJson:String):String? {
        val steps=QueuedChatRequest.fromJson(contextJson).previousSteps
        val last=steps.lastOrNull()?:return null
        if(last.tool !in setOf("open_pc_browser_page","read_pc_browser_page")||!last.evidence.effectNotApplied||
            last.evidence.summary!=BrowserAgentTools.PHONE_AUTH_REQUIRED)return null
        val recorded=(Json.parseToJsonElement(contextJson).jsonObject[PC_LOGIN_ORIGIN_KEY] as? JsonPrimitive)?.content
        if(recorded!=null)return recorded.takeIf {com.user.localagent.compute.PcLoginSite.origin(it)==it}
        return com.user.localagent.compute.PcLoginSite.KAIRB.takeIf {canReopenPcLogin(steps)}
    }

    fun pcTaskPage(contextJson:String):String? {
        val origin=pcLoginOrigin(contextJson)?:return null
        val recorded=(Json.parseToJsonElement(contextJson).jsonObject[PC_LOGIN_TASK_PAGE_KEY] as? JsonPrimitive)?.content
        return BrowserLoginRoutes.pairedTaskPage(recorded,origin)
            ?:pcTaskFromSteps(QueuedChatRequest.fromJson(contextJson).previousSteps,origin)
    }

    fun pcTaskFromSteps(steps:List<HarnessStep>,origin:String,observations:List<ObservedToolOutcome> = emptyList()):String? {
        if(steps.lastOrNull()?.tool !in setOf("open_pc_browser_page","read_pc_browser_page"))return null
        val last=steps.lastOrNull(::changesPcPage)?:return null
        val raw=when {
            last.tool==PcBrowserToolCatalog.OPEN -> (last.arguments["url"] as? JsonPrimitive)?.content
            verifiedNavigation(last) -> {
                val observed=observations.lastOrNull {it.call.name==last.tool && it.call.arguments==last.arguments}?:return null
                if(observed.result.verificationSummary!=PC_DESTINATION_OBSERVED ||
                    observedGoalProgress(observed.call,observed.result)!=last.evidence.progressDigest)return null
                (Json.parseToJsonElement(observed.result.content).jsonObject["url"] as? JsonPrimitive)?.content
            }
            else -> null
        }
        return BrowserLoginRoutes.pairedTaskPage(raw,origin)
    }

    fun changesPcPage(step:HarnessStep):Boolean =
        step.tool in PcBrowserToolCatalog.names && step.tool!=PcBrowserToolCatalog.READ &&
            !verifiedScroll(step) && !staleActionReadBack(step)

    fun canReopenPcLogin(steps:List<HarnessStep>):Boolean {
        if(!safeSteps(steps)||steps.last().tool !in setOf("open_pc_browser_page","read_pc_browser_page"))return false
        val open=steps.lastOrNull {it.tool=="open_pc_browser_page"}?:return false
        val raw=(open.arguments["url"] as? JsonPrimitive)?.content?:return false
        if(!com.user.localagent.core.WebAgentPolicy.urlAllowed(raw))return false
        val uri=runCatching {URI(raw)}.getOrNull()?:return false
        return uri.scheme=="https"&&uri.port in setOf(-1,443)&&uri.host in setOf("kairb.org","www.kairb.org")
    }

    fun ownerLoginPage(steps:List<HarnessStep>):String? {
        if(!safeSteps(steps))return null
        val open=steps.last().takeIf {it.tool=="open_app_browser_page"}?:return null
        val raw=(open.arguments["url"] as? JsonPrimitive)?.content?:return null
        if(!com.user.localagent.core.WebAgentPolicy.urlAllowed(raw))return null
        val uri=runCatching{URI(raw)}.getOrNull()?:return null
        if(!uri.scheme.equals("https",true)||uri.port !in setOf(-1,443))return null
        if(uri.host.equals("hallymedu.co.kr",true))return "https://hallymedu.co.kr/new_home/My/login/"
        return URI("https",null,uri.host,-1,"/",null,null).toASCIIString()
    }

    fun canPauseAfterStatusTimeout(stage:String, pendingCallId:String?, lastObservedId:String?, steps:List<HarnessStep>):Boolean =
        stage=="PC_BRIDGE_TIMEOUT_GET_SESSION_STATUS" && lastObservedId!=null &&
            pendingCallId==lastObservedId && safeSteps(steps)

    fun safeSteps(steps:List<HarnessStep>):Boolean {
        val auth=steps.lastOrNull() ?: return false
        if(auth.tool !in setOf("open_app_browser_page","read_app_browser_page","open_pc_browser_page","read_pc_browser_page") ||
            auth.evidence.state!=VerificationState.FAILED || !auth.evidence.effectNotApplied ||
            auth.evidence.summary!=BrowserAgentTools.PHONE_AUTH_REQUIRED)return false
        return safeBeforeLogin(steps.dropLast(1))
    }

    private fun verifiedScroll(step:HarnessStep):Boolean {
        if(step.tool !in setOf(PcBrowserToolCatalog.ACTION,AppBrowserToolCatalog.ACTION) || step.evidence.tool!=step.tool ||
            step.evidence.state!=VerificationState.VERIFIED || step.evidence.effectNotApplied)return false
        val args=step.arguments
        return args.keys.all { it in setOf("action","snapshotId","direction") } &&
            args["action"]==JsonPrimitive("scroll") &&
            (args["snapshotId"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() }==true &&
            (args["direction"]==null || args["direction"] in setOf(JsonPrimitive("up"),JsonPrimitive("down")))
    }

    private fun staleActionReadBack(step:HarnessStep):Boolean = step.tool==PcBrowserToolCatalog.ACTION &&
        step.evidence.tool==step.tool && step.evidence.state==VerificationState.FAILED && step.evidence.effectNotApplied &&
        step.evidence.summary==PC_STALE_ACTION_READBACK

    fun isNavigationReceipt(tool:String,summary:String):Boolean =
        tool==PcBrowserToolCatalog.ACTION && summary==PC_DESTINATION_OBSERVED ||
            tool==AppBrowserToolCatalog.ACTION && summary==BrowserNavigationRule.VERIFIED_SUMMARY

    private fun verifiedNavigation(step:HarnessStep):Boolean = step.evidence.tool==step.tool &&
        step.evidence.state==VerificationState.VERIFIED && !step.evidence.effectNotApplied && step.evidence.progressDigest!=null &&
        step.arguments["action"]==JsonPrimitive("click") && isNavigationReceipt(step.tool,step.evidence.summary) &&
        (step.tool==PcBrowserToolCatalog.ACTION ||
            BrowserNavigationRule.LABEL in step.arguments && BrowserNavigationRule.VERIFY in step.arguments)

    fun safeBeforeLogin(steps:List<HarnessStep>)=steps.all { step ->
        verifiedScroll(step) || verifiedNavigation(step) || staleActionReadBack(step) ||
            (ToolReadPolicy.isReadOnly(step.tool)||step.tool in setOf("open_app_browser_page","open_pc_browser_page")) &&
                (step.evidence.state==VerificationState.VERIFIED || step.evidence.effectNotApplied)
    }
}
