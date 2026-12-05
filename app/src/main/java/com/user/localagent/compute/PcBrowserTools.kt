package com.user.localagent.compute

import android.content.Context
import com.user.localagent.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.net.URI
import java.util.Locale
import uniffi.ziphap_android.nativeBrowserNavigationTarget
import uniffi.ziphap_android.nativeEvaluateMediaRule
import uniffi.ziphap_android.nativeLessonProbeDelayMs
import uniffi.ziphap_android.NativeMediaFacts
import uniffi.ziphap_android.NativeMediaRuleResult

/** Owner switch per browser: on by default (each browser profile starts with no logins); turning it off persists. */
class BrowserAgentSettings private constructor(context:Context,name:String) {
    companion object {
        private val instances=mutableMapOf<String,BrowserAgentSettings>()
        fun pc(context:Context)=get(context,"pc_browser_v1")
        fun app(context:Context)=get(context,"app_browser_v1")
        @Synchronized private fun get(context:Context,name:String)=instances.getOrPut(name){BrowserAgentSettings(context.applicationContext,name)}
    }
    private val prefs=context.getSharedPreferences(name,Context.MODE_PRIVATE)
    fun enabled():Boolean=!prefs.getBoolean("owner_off",false)
    fun setEnabled(on:Boolean){prefs.edit().putBoolean("owner_off",!on).apply()}
}

/** Executes open/read/action for one browser; refusals come back as {"error": CODE}. */
typealias BrowserBackend = suspend (operation:String,body:JsonObject)->JsonObject

internal sealed interface PairedMediaRead {
    data object Unavailable : PairedMediaRead
    data object SessionGone : PairedMediaRead
    data class Observed(val page:com.user.localagent.integrations.MediaEndWatcher.Observation) : PairedMediaRead
}

internal fun classifyPairedMediaRead(status:Int,page:JsonObject):PairedMediaRead {
    if(status==409&&page["error"]==JsonPrimitive("BROWSER_WORK_SESSION_GONE"))return PairedMediaRead.SessionGone
    if(status!=200||page["error"]!=null||page["blocked"]==JsonPrimitive(true)||
        page["externalHandoffBlocked"]==JsonPrimitive(true))return PairedMediaRead.Unavailable
    if(page["loginRequired"]==JsonPrimitive(true))return PairedMediaRead.Observed(
        com.user.localagent.integrations.MediaEndWatcher.Observation("",null,loginRequired=true))
    val url=(page["url"] as? JsonPrimitive)?.takeIf {it.isString}?.content?.takeIf {it.isNotBlank()}
        ?:return PairedMediaRead.Unavailable
    val media=page["media"] as? JsonObject?:return PairedMediaRead.Unavailable
    val player=when(media["status"]) {
        JsonPrimitive("observed")->BrowserMediaSample.from(media)?:return PairedMediaRead.Unavailable
        JsonPrimitive("player_unavailable")->null
        else->return PairedMediaRead.Unavailable
    }
    return PairedMediaRead.Observed(com.user.localagent.integrations.MediaEndWatcher.Observation(url,player))
}

/**
 * One instance per request executor and browser: remembers the last page snapshot so owner approval names the
 * real control. Irreversible clicks and typing outside search boxes need the owner; the browser itself refuses
 * login/card/OTP fields. PC actions use a one-time approval token. In-app actions use the
 * snapshot ID attached to the owner's approval.
 */
class BrowserAgentTools(private val catalog:BrowserToolCatalog,private val where:String,private val enabled:()->Boolean,
    private val completedMediaWait:suspend ()->WaitCondition.MediaEnd?={null},private val backend:BrowserBackend) {
    companion object {
        private const val APP_APPROVED_SNAPSHOT="approvedAppSnapshot"
        internal const val PHONE_AUTH_REQUIRED="PHONE_BROWSER_AUTH_REQUIRED"
        internal const val PC_AUTH_REQUIRED="PC_BROWSER_AUTH_REQUIRED"
        internal fun pcReadFallback(context:Context):BrowserBackend = {operation,body->
            check(operation=="open"&&BrowserAgentSettings.pc(context).enabled())
            pcRequest(context,"public-read",body)
        }
        private fun origin(url:String):String? {
            if(!WebAgentPolicy.urlAllowed(url))return null
            val uri=URI(url)
            if(!uri.scheme.equals("https",true)||uri.port !in setOf(-1,443))return null
            return URI("https",null,uri.host,-1,null,null,null).toASCIIString()
        }
        internal fun fallbackUrlAllowed(url:String):Boolean {
            if(origin(url)==null)return false
            val uri=URI(url)
            return uri.rawQuery==null&&uri.rawFragment==null&&uri.rawPath.split('/').none{
                it.length>64||it.lowercase() in setOf("login","signin","auth","oauth","authorize","token","session","verify","otp")
            }
        }
        internal fun samePublicPage(url:String,actual:String):Boolean =
            fallbackUrlAllowed(url)&&fallbackUrlAllowed(actual)&&origin(actual)==origin(url)&&
                URI(actual).rawPath.trimEnd('/')==URI(url).rawPath.trimEnd('/')

        internal fun readablePage(url:String,result:JsonObject):Boolean {
            if(result["error"]!=null||result["blocked"]==JsonPrimitive(true)||
                result["loginRequired"]==JsonPrimitive(true))return false
            val actual=(result["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?:return false
            return samePublicPage(url,actual)&&
                (result["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank()==true
        }
        private suspend fun pcRequest(context:Context,operation:String,body:JsonObject):JsonObject {
            val transport=PcTransport(context)
            val config=transport.available(waitForRestart=true)?:error("PC에 연결하지 못했습니다. 집 밖이면 휴대폰의 Tailscale을 켜주세요.")
            return transport.jsonWithStatus(config,"/v1/browser/$operation",body,85_000).second
        }
        internal suspend fun releasePairedWork(context:Context,workKey:String,revision:Long?):Boolean {
            val settings=PcComputeSettings.get(context)
            if(revision==null||settings.captureTextAuthority().revision!=revision)return true
            val transport=PcTransport(context)
            val config=transport.available()?:return false
            repeat(3) {
                if(settings.captureTextAuthority().revision!=revision)return true
                val (status,body)=transport.jsonWithStatus(config,"/v1/browser/release",buildJsonObject {put("work",workKey)},4_000)
                if(body["error"]!=JsonPrimitive("BROWSER_WORK_BUSY"))return status in 200..299 && body["closed"]==JsonPrimitive(true)
                delay(500)
            }
            return false
        }
        internal data class PairedPdf(val bytes:ByteArray,val sourceSha256:String?,val officialKairbCoursePdf:Boolean=false)

        internal suspend fun readPairedPdf(context:Context,key:String,snapshot:String,ref:String):PairedPdf {
            check(BrowserAgentSettings.pc(context).enabled())
            val transport=PcTransport(context)
            val connection=transport.available()?:throw PcBrowserNotConnected()
            val (status,response)=transport.jsonWithStatus(connection,"/v1/browser/save-pdf",buildJsonObject {
                put("work",key);put("snapshotId",snapshot);put("ref",ref)
            },30_000,maxResponseBytes=3*1024*1024)
            check(status==200){"PC에서 확인한 PDF 링크를 다시 읽어 주세요."}
            val value=response["pdfBase64"]?.jsonPrimitive?.contentOrNull.orEmpty()
            check(value.length in 8..2_796_204)
            val bytes=java.util.Base64.getDecoder().decode(value).also {
                check(it.size<=com.user.localagent.web.PublicWebClient.MAX_BYTES)
            }
            val source=response["sourceSha256"]?.jsonPrimitive?.contentOrNull?.takeIf {it.matches(Regex("[a-f0-9]{64}"))}
            return PairedPdf(bytes,source,response["officialKairbCoursePdf"]==JsonPrimitive(true))
        }
        internal suspend fun samplePairedMedia(context:Context,workKey:String):PairedMediaRead {
            if(!BrowserAgentSettings.pc(context).enabled())return PairedMediaRead.Unavailable
            val transport=PcTransport(context)
            val config=transport.available(waitForRestart=true)?:return PairedMediaRead.Unavailable
            val (status,page)=transport.jsonWithStatus(config,"/v1/browser/read",
                buildJsonObject {put("work",workKey);put("observeMedia",true)},85_000)
            return classifyPairedMediaRead(status,page)
        }
        fun pc(context:Context,work:suspend ()->com.user.localagent.integrations.AppWebAgent.WorkBinding?,
                session:suspend ()->String?,recoverAuth:suspend ()->String?,recoverTarget:suspend ()->String?,
                completedMediaWait:suspend ()->WaitCondition.MediaEnd?,formReopenTarget:suspend ()->String?={null}):BrowserAgentTools {
            var authenticatedPageRead=false
            val formRecovery = PcFormReadRecovery()
            return BrowserAgentTools(PcBrowserToolCatalog,"PC 백그라운드 브라우저",{BrowserAgentSettings.pc(context).enabled()},completedMediaWait){operation,body->
                val transport=PcTransport(context)
                val config=transport.available(waitForRestart=true)?:throw PcBrowserNotConnected()
                val workKey=checkNotNull(session()){"PC 브라우저 작업을 확인할 수 없어요."}
                suspend fun openPaired(url:String,timeout:Int):JsonObject {
                    val fields=mapOf("work" to JsonPrimitive(workKey),"url" to JsonPrimitive(url))
                    val saved=PairedWebsiteSessionKeys.openFields(context,url)
                    val result=transport.jsonWithStatus(config,"/v1/browser/open",JsonObject(fields+saved),timeout).second
                    return if(saved.isNotEmpty()&&result["error"]==JsonPrimitive("URL_NOT_ALLOWED"))
                        transport.jsonWithStatus(config,"/v1/browser/open",JsonObject(fields),timeout).second else result
                }
                formRecovery.beforeRequest(operation)
                var result=if(operation=="open")openPaired(body.getValue("url").jsonPrimitive.content,85_000)
                    else transport.jsonWithStatus(config,"/v1/browser/$operation",JsonObject(body+("work" to JsonPrimitive(workKey))),85_000).second
                if (formRecovery.onResponse(operation, result)) {
                    formReopenTarget()?.let { url ->
                        val opened = openPaired(url, 28_000)
                        result = if (opened["respondentDraft"] == JsonPrimitive(true)) JsonObject(opened + mapOf(
                            "formReopened" to JsonPrimitive(true),
                            "note" to JsonPrimitive("설문을 다시 열었어요. 이전 입력이 남아 있는지 현재 화면에서 확인하세요.")
                        )) else opened
                    }
                }
                val binding=work()
                val expected=if(operation=="read"&&!authenticatedPageRead&&binding!=null)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        com.user.localagent.integrations.AppWebAgent.get(context).confirmedPcOriginFor(binding)
                    }?:recoverAuth()
                else null
                val target=expected?.let { recoverTarget() }
                fun matchesTarget(page:JsonObject):Boolean = target==null ||
                    com.user.localagent.integrations.BrowserLoginRoutes.pairedTaskPage(
                        (page["url"] as? JsonPrimitive)?.contentOrNull,checkNotNull(expected))==target
                if(target!=null&&(result["error"]==JsonPrimitive("BROWSER_WORK_SESSION_GONE") ||
                    result["error"]==null&&result["loginRequired"]==JsonPrimitive(false)&&!matchesTarget(result))){
                    result=openPaired(target,28_000)
                    // The navigation restores the destination, then the original read supplies any requested observation.
                    if(result["error"]==null&&result["loginRequired"]==JsonPrimitive(false)&&matchesTarget(result))
                        result=transport.jsonWithStatus(config,"/v1/browser/read",
                            JsonObject(body+("work" to JsonPrimitive(workKey))),28_000).second
                }
                if(expected!=null && result["loginRequired"]!=JsonPrimitive(true) && result["error"]==null){
                    val actual=result["url"]?.jsonPrimitive?.contentOrNull
                    if(result["loginRequired"]!=JsonPrimitive(false)||PcLoginSite.origin(actual)!=expected||
                        !matchesTarget(result)||
                        result["snapshotId"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()||result["blocked"]==JsonPrimitive(true)||
                        result["externalHandoffBlocked"]==JsonPrimitive(true))
                        return@BrowserAgentTools buildJsonObject { put("error","OWNER_LOGIN_PAGE_CHANGED") }
                    authenticatedPageRead=true
                }
                val observedUrl=result["url"]?.jsonPrimitive?.contentOrNull ?: body["url"]?.jsonPrimitive?.contentOrNull
                val observedOrigin=PcLoginSite.origin(observedUrl)
                if(binding!=null && observedOrigin!=null &&
                    result["loginRequired"]==JsonPrimitive(false) && result["blocked"]!=JsonPrimitive(true) &&
                    result["snapshotId"] is JsonPrimitive) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    val path=URI(observedUrl).path
                    val media=result["media"] as? JsonObject
                    val stage=when {
                        media?.get("ended")==JsonPrimitive(true) -> "영상 종료 확인 · 사이트 진도 확인 필요"
                        media?.get("status")==JsonPrimitive("observed") -> "강의 플레이어 확인"
                        observedOrigin==PcLoginSite.KAIRB && path=="/cme/cme_ing.php" -> "수강 목록 확인"
                        observedOrigin==PcLoginSite.KAIRB && path=="/cme/cme_detail_view.php" -> "강의 상세 확인"
                        else -> "사이트 페이지 확인"
                    }
                    com.user.localagent.integrations.AppWebAgent.get(context).recordPcWork(binding,stage,stage,host=URI(observedOrigin).host)
                }
                val loginOrigin=result["loginOrigin"]?.jsonPrimitive?.contentOrNull?.takeIf {PcLoginSite.origin(it)==it}
                    ?:observedOrigin
                // An action can hit the site's login wall. Only bind a form for an explicit login
                // origin reported by the paired browser. The action result stays unverified.
                val mayOfferLogin=operation in setOf("open","read") ||
                    (operation=="act" && result["loginOrigin"]==JsonPrimitive(PcLoginSite.HALLYM))
                val offer=if(mayOfferLogin && result["loginRequired"]==JsonPrimitive(true) && binding!=null &&
                    loginOrigin!=null && (expected==null||expected==loginOrigin)) try {
                    PairedWebsiteLogin.prepare(context,config,workKey,loginOrigin)
                } catch(cancel:CancellationException){throw cancel}
                  catch(_:Exception){null}
                else null
                if(offer!=null && binding!=null && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate){
                        com.user.localagent.integrations.AppWebAgent.get(context).offerPcLogin(binding,offer)
                    }) JsonObject(result+("nativeOwnerCard" to JsonPrimitive(true))) else result
            }
        }
        fun app(context:Context,work:suspend ()->com.user.localagent.integrations.AppWebAgent.WorkBinding?={null},
                deferLogin:()->Boolean={false})=BrowserAgentTools(AppBrowserToolCatalog,"앱 브라우저",{BrowserAgentSettings.app(context).enabled()}){operation,body->
            val web=com.user.localagent.integrations.AppWebAgent.get(context)
            val binding=work()
            when(operation){
                "open"->web.open(body.getValue("url").jsonPrimitive.content,body["showOnPhone"]==JsonPrimitive(true),binding,deferLogin())
                "read"->web.read(body["observeMedia"]==JsonPrimitive(true),binding,deferLogin())
                else->web.act(body,body[APP_APPROVED_SNAPSHOT]?.jsonPrimitive?.contentOrNull,binding)
            }
        }
    }
    private data class Element(val label:String,val tag:String,val type:String,val needsApproval:Boolean,
        val routineInput:Boolean)
    private var last:Triple<String,String,Map<String,Element>>?=null // snapshotId, url, elements
    private val reviewAmounts = Regex(
        "(?:총\\s*결제\\s*금액|최종\\s*결제\\s*금액|결제\\s*예정\\s*금액|총\\s*금액|총액|현장\\s*(?:결제|요금)|예약금)[:：\\s]{0,12}(?:₩\\s*)?[0-9][0-9,]{0,14}\\s*원"
    )
    private val reservationReviewFact=Regex(
        "^(?:상품명|객실명|객실|자리|사이트\\s*번호|체크인|체크아웃|입실|퇴실|이용\\s*기간|예약\\s*일정|이용\\s*인원|인원|결제\\s*기한|환불\\s*규정|취소\\s*조건)\\s*[:：]\\s*\\S.{0,110}$"
    )
    private var lastPage:JsonObject?=null
    private var initialOrigin:String?=null
    private var publicSearchPage=false
    private var recoveredTarget:String?=null
    private var ruleRecoveryBlocked=false
    private var ruleEffectUncertain=false
    private var pcApprovalOutcomeUncertain = false
    private data class MediaWatch(val url:String,val player:String,val epoch:Int,val progress:BrowserMediaProgress)
    private var mediaWatch:MediaWatch?=null

    fun review(call:ToolCall):Pair<Boolean,String?> {
        if(call.name!=catalog.action)return false to null
        catalog.validate(call)
        if(catalog==AppBrowserToolCatalog&&BrowserNavigationRule.from(call)!=null)return false to null
        if(recoveredTarget!=null)return false to null
        val action=call.arguments.getValue("action").jsonPrimitive.content
        val snapshot=last?.takeIf{it.first==call.arguments.getValue("snapshotId").jsonPrimitive.content}
        val element=call.arguments["ref"]?.jsonPrimitive?.content?.let{snapshot?.third?.get(it)}
        // A stale PC action will only get an observation in execute, so do not ask the owner to approve it.
        if(catalog==PcBrowserToolCatalog&&(snapshot==null||("ref" in call.arguments&&element==null)))return false to null
        val search=element!=null&&WebAgentPolicy.isSearchField(WebAgentPolicy.Element("",element.tag,type=element.type,label=element.label))
        val needs=when(action){
            "click"->element==null||element.needsApproval
            "type"->element?.routineInput!=true && !search
            "press_enter"->!search
            else->false
        }
        val text=call.arguments["text"]?.jsonPrimitive?.content
        val review=buildString {
            append(where).append(" 동작\n페이지: ").append(snapshot?.second?:"(최근에 읽은 페이지 아님)")
            append("\n동작: ").append(action)
            element?.let{append("\n대상: ").append(it.label.ifBlank{it.tag})}
            text?.let{append("\n입력: ").append(it)}
            if(action=="click"&&element?.needsApproval==true) {
                append("\n결제·주문·예약·전송처럼 되돌리기 어려운 동작일 수 있습니다.")
                val pageText = lastPage?.takeIf { it.string("snapshotId") == snapshot?.first }?.string("text").orEmpty()
                reviewAmounts.findAll(pageText).map { it.value.replace(Regex("\\s+"), " ") }
                    .distinct().take(5).forEach { append('\n').append(it) }
                pageText.lineSequence().map(String::trim).filter(reservationReviewFact::matches)
                    .map(com.user.localagent.data.WorkTraceCodec::redactPublicExplanation)
                    .filter(String::isNotBlank).distinct().take(8).forEach { append('\n').append(it) }
            }
        }
        return needs to review
    }

    internal fun delegatedAssessmentSnapshot(call:ToolCall,scope:com.user.localagent.core.DelegationScope):String? {
        if(catalog!=AppBrowserToolCatalog||call.name!=catalog.action||call.arguments["action"]!=JsonPrimitive("click")||
            BrowserNavigationRule.from(call)!=null)return null
        val page=lastPage?:return null
        val id=page.string("snapshotId")
        if(!rulePage(page)||id!=call.arguments.string("snapshotId"))return null
        val field=ruleElements(page).singleOrNull { it.string("ref")==call.arguments.string("ref") }?:return null
        if(field["disabled"]!=JsonPrimitive(false)||field["sensitive"]!=JsonPrimitive(false))return null
        return id.takeIf { com.user.localagent.core.DelegatedSubmission.permitsAssessmentForm(
            scope,page.string("url"),field.string("assessmentForm"),field.string("label")) }
    }

    suspend fun execute(call:ToolCall,approvedSnapshot:String?=null,pcFallback:BrowserBackend?=null,canRefreshPage:Boolean=false,
        verifyRuleAccess:suspend ()->Unit={}):ToolResult {
        catalog.validate(call)
        check(enabled()){"설정에서 '$where 에이전트'가 꺼져 있습니다."}
        if(call.name==catalog.read) {
            catalog.mediaRule(call)?.let { rule->
                if(recoveredTarget!=null)return refused(call,"RULE_SOURCE_CHANGED")
                return observeMedia(call,rule,verifyRuleAccess,pcFallback!=null)
            }
        }
        if(call.name==catalog.action&&ruleEffectUncertain)return refused(call,"RULE_EFFECT_PENDING")
        if(call.name==catalog.action&&recoveredTarget!=null)return refused(call,"SNAPSHOT_STALE")
        if(catalog==AppBrowserToolCatalog&&call.name==catalog.action) {
            BrowserNavigationRule.from(call)?.let { rule->
                if(approvedSnapshot!=null||ruleRecoveryBlocked)return refused(call,"RULE_EFFECT_PENDING")
                return runNavigationRule(call,rule,verifyRuleAccess)
            }
        }
        val pcAction=catalog==PcBrowserToolCatalog&&call.name==catalog.action
        val observed=last
        val ref=call.arguments["ref"]?.jsonPrimitive?.contentOrNull
        if(pcAction&&(observed==null||observed.first!=call.arguments.string("snapshotId")||(ref!=null&&ref !in observed.third)))
            return refreshAfterStaleAction(call,canRefreshPage,verifyRuleAccess)
        val attemptedControl=if(call.arguments["action"]==JsonPrimitive("click")&&
            call.arguments["snapshotId"]?.jsonPrimitive?.contentOrNull==observed?.first)
            ref?.let { observed?.third?.get(it)?.label } else null
        val approvedPcTarget=pcAction&&approvedSnapshot!=null&&observed!=null&&observed.first==approvedSnapshot&&
            call.arguments["snapshotId"]?.jsonPrimitive?.contentOrNull==approvedSnapshot&&ref!=null&&ref in observed.third
        if (pcAction && pcApprovalOutcomeUncertain && (review(call).first || approvedSnapshot != null))
            return refused(call, "TRANSACTION_READBACK_REQUIRED", attemptedControl = attemptedControl)
        if(pcAction&&(review(call).first||approvedSnapshot!=null)&&!approvedPcTarget)
            return refused(call,"APPROVAL_MISMATCH")
        val (operation,body)=when(call.name){
            catalog.open->"open" to buildJsonObject{
                put("url",call.arguments.getValue("url"))
                if(catalog==AppBrowserToolCatalog&&call.arguments["showOnPhone"]==JsonPrimitive(true))put("showOnPhone",true)
            }
            catalog.read->"read" to buildJsonObject{}
            else->{
                val arguments=if(catalog==AppBrowserToolCatalog){
                    val modelArguments=call.arguments-APP_APPROVED_SNAPSHOT
                    if(approvedSnapshot==null)modelArguments else modelArguments+(APP_APPROVED_SNAPSHOT to JsonPrimitive(approvedSnapshot))
                }else call.arguments-"approvalId"
                "act" to JsonObject(arguments)
            }
        }
        if(operation=="open"){
            last=null
            lastPage=null
            mediaWatch=null
            recoveredTarget=null
            val targetUrl=body.getValue("url").jsonPrimitive.content
            initialOrigin=origin(targetUrl)
            publicSearchPage=com.user.localagent.integrations.BrowserLoginRoutes.isPublicSearch(targetUrl)
        }
        var result=backend(operation,body)
        if(result["status"]?.jsonPrimitive?.contentOrNull=="approval_required"&&call.name==catalog.action){
            // A worker challenge is not owner consent. Echo only its token for a host-approved target.
            if(!approvedPcTarget)return refused(call,"APPROVAL_MISMATCH")
            val token=result["approvalId"] as? JsonPrimitive
            if(token==null||!token.isString||!Regex("[0-9a-f]{32}").matches(token.content))
                return refused(call,"APPROVAL_MISMATCH")
            pcApprovalOutcomeUncertain = true
            result = try {
                backend(operation, JsonObject(body + ("approvalId" to token)))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                buildJsonObject { put("error", "ACTION_OUTCOME_UNKNOWN") }
            }
            val commitError = result["error"]?.jsonPrimitive?.contentOrNull
            pcApprovalOutcomeUncertain = commitError != null &&
                commitError !in setOf("SNAPSHOT_STALE", "APPROVAL_MISMATCH", "ELEMENT_UNAVAILABLE", "ELEMENT_OBSCURED")
            if (pcApprovalOutcomeUncertain && commitError != "ACTION_OUTCOME_UNKNOWN")
                result = buildJsonObject { put("error", "ACTION_OUTCOME_UNKNOWN") }
            if(result["status"]?.jsonPrimitive?.contentOrNull=="approval_required")return refused(call,"APPROVAL_MISMATCH")
        }
        val target=recoveredTarget
        if(result["loginRequired"]==JsonPrimitive(true)&&publicSearchPage&&call.name!=catalog.action)
            return refused(call,"PUBLIC_SEARCH_LOGIN_WALL")
        if(result["loginRequired"]==JsonPrimitive(true)&&!(operation=="read"&&target!=null))
            return authenticationRequired(call,result["phoneBrowserVisible"]==JsonPrimitive(true),
                authOrigin=result.string("loginOrigin").takeIf{origin(it)==it},
                pcSession=catalog==PcBrowserToolCatalog && result["nativeOwnerCard"]!=JsonPrimitive(true))
        val phoneError=result["error"]?.jsonPrimitive?.contentOrNull
        if(operation=="read"&&target!=null){
            if(!readablePage(target,result))
                return recoverPublicPage(call,target,pcFallback)?:refused(call,"PC_RECOVERY_UNAVAILABLE")
            recoveredTarget=null
        }
        if(catalog==AppBrowserToolCatalog&&operation=="open"&&body["showOnPhone"]!=JsonPrimitive(true)&&
            phoneError in setOf("PAGE_TIMEOUT","PAGE_UNREADABLE","PAGE_UNREACHABLE")){
            val url=body.getValue("url").jsonPrimitive.content
            if(fallbackUrlAllowed(url))recoverPublicPage(call,url,pcFallback)?.let{return it}
        }
        val error=phoneError
        if(error!=null){
            if(error=="ACTION_OUTCOME_UNKNOWN"){
                last=null
                lastPage=null
                ruleRecoveryBlocked=true
                return ToolResult(call.id,false,browserFailure(error,attemptedControl=attemptedControl,
                    navigationError=result.string("navigationError")),
                    VerificationState.UNVERIFIED,"$where 동작 결과 미확인")
            }
            if(pcAction&&error=="SNAPSHOT_STALE")return refreshAfterStaleAction(call,canRefreshPage,verifyRuleAccess)
            if(error in setOf("SNAPSHOT_STALE","ELEMENT_OBSCURED","SEOUL_RESERVATION_ACCESS_REDIRECT")){last=null;lastPage=null}
            return refused(call,error,(result["phoneBrowserVisible"] as? JsonPrimitive)?.booleanOrNull,attemptedControl)
        }
        val course=call.arguments[PcBrowserToolCatalog.COURSE_TITLE]?.jsonPrimitive?.contentOrNull
        if(catalog==PcBrowserToolCatalog&&operation=="read"&&course!=null&&
            result.string("url")?.substringBefore('?')==PcBrowserToolCatalog.KAIRB_COMPLETED_URL&&
            result["loginRequired"]==JsonPrimitive(false)&&rulePage(result)&&
            (result["completedCourseTitles"] as? JsonArray)?.count {it==JsonPrimitive(course)}==1)
            result=JsonObject(result+("verifiedCompletedCourseTitle" to JsonPrimitive(course)))
        remember(result)
        return ToolResult(call.id,true,compact(result),VerificationState.VERIFIED,
            when {
                pcFormDraftObserved(call,result) -> PC_FORM_DRAFT_OBSERVED
                pcNavigationDestination(call,result)!=null -> PC_DESTINATION_OBSERVED
                result["pageChanged"]==JsonPrimitive(false)->"$where 클릭 후 화면 전환 미확인"
                result["performed"]==null->"$where 페이지를 실제로 읽음"
                else->"$where 동작 후 페이지를 다시 읽음"
            })
    }

    private suspend fun runNavigationRule(call:ToolCall,rule:BrowserNavigationRule,verifyAccess:suspend ()->Unit):ToolResult {
        val original=lastPage?:return refused(call,"RULE_SOURCE_CHANGED")
        val source=original.string("url")
        val originalRef=call.arguments.string("ref")
        if(original.string("snapshotId")!=call.arguments.string("snapshotId")||!rulePage(original)||
            original["truncated"]!=JsonPrimitive(false))return refused(call,"RULE_SOURCE_CHANGED")
        val first=ruleElements(original).singleOrNull {it.string("ref")==originalRef}
            ?:return refused(call,"RULE_LINK_UNPROVEN")
        val destination=first.string("ruleHref")
        if(!BrowserNavigationRule.sameSiteLink(source,destination)||!matchesRule(first,rule,destination)||
            rule.sees(original.string("title"),original.string("text")))return refused(call,"RULE_LINK_UNPROVEN")

        suspend fun checkAccess() {
            currentCoroutineContext().ensureActive()
            verifyAccess()
            check(enabled()){"브라우저 사용이 중지됐습니다."}
        }
        suspend fun read():JsonObject {
            checkAccess()
            return backend("read",buildJsonObject {})
        }

        repeat(2) {
            val fresh=withTimeoutOrNull(4_000){read()}?:return refused(call,"RULE_SOURCE_CHANGED")
            if(fresh["loginRequired"]==JsonPrimitive(true))return authenticationRequired(call)
            remember(fresh)
            val matches=ruleElements(fresh)
            val index=nativeBrowserNavigationTarget(
                sameSource=rulePage(fresh)&&fresh.string("url")==source,
                completeObservation=fresh["truncated"]==JsonPrimitive(false),
                markerAlreadyVisible=rule.sees(fresh.string("title"),fresh.string("text")),
                matchedControls=matches.map {matchesRule(it,rule,destination)},
            )?.toInt()?:return refused(call,"RULE_LINK_UNPROVEN")
            val ref=matches[index].string("ref")
            if(!Regex("e[0-9]{1,4}").matches(ref))return refused(call,"RULE_LINK_UNPROVEN")
            checkAccess()
            val acted=try {
                backend("act",buildJsonObject {
                    put("action","click");put("snapshotId",fresh.string("snapshotId"));put("ref",ref);put("ruleHref",destination)
                })
            } catch (cancel:CancellationException) { throw cancel }
            catch (_:Exception) { null }
            if(acted?.string("error") in setOf("SNAPSHOT_STALE","ELEMENT_UNAVAILABLE"))return@repeat
            if(acted?.get("loginRequired")==JsonPrimitive(true)){
                ruleEffectUncertain=true
                return authenticationRequired(call)
            }
            val lostReply=acted==null||acted.string("error")=="ACTION_OUTCOME_UNKNOWN"
            if(acted!=null && !lostReply && (acted["performed"] !is JsonObject || acted["error"]!=null))return uncertainRule(call)

            // A dispatched click may replace the renderer before its callback arrives.
            // Only a fresh observation of the bound destination AND its marker settles it.
            var page=acted?:JsonObject(emptyMap())
            val verified=try {
                withTimeoutOrNull(8_000) {
                    repeat(4) {attempt->
                        if(attempt>0)delay(650)
                        if(attempt>0||lostReply)page=read()
                        if(!rulePage(page)||page.string("url")!=destination) {
                            // The renderer may still be showing the exact source while it loads the known link.
                            if(!rulePage(page)||page.string("url")!=source)return@withTimeoutOrNull false
                        } else if(rule.sees(page.string("title"),page.string("text"))) {
                            checkAccess()
                            return@withTimeoutOrNull true
                        }
                    }
                    false
                }
            } catch (cancel:CancellationException) { throw cancel }
            catch (_:Exception) { false }
            if(page["loginRequired"]==JsonPrimitive(true)){
                ruleEffectUncertain=true
                return authenticationRequired(call)
            }
            if(verified!=true)return uncertainRule(call)
            remember(page)
            return ToolResult(call.id,true,compact(JsonObject(page+("navigationRuleStatus" to JsonPrimitive("verified")))),
                VerificationState.VERIFIED,BrowserNavigationRule.VERIFIED_SUMMARY)
        }
        return refused(call,"RULE_SOURCE_CHANGED")
    }

    private fun JsonObject.string(key:String)=(this[key] as? JsonPrimitive)?.takeIf {it.isString}?.content.orEmpty()
    private fun ruleElements(page:JsonObject)=(page["elements"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    private fun rulePage(page:JsonObject)=page["error"]==null&&page["blocked"]!=JsonPrimitive(true)&&
        page["externalHandoffBlocked"]==null&&page["loginRequired"]!=JsonPrimitive(true)&&page.string("snapshotId").isNotBlank()
    private fun matchesRule(item:JsonObject,rule:BrowserNavigationRule,destination:String)=
        item.string("tag")=="a"&&item.string("label")==rule.label&&item.string("ruleHref")==destination&&
            listOf("disabled","editable","sensitive","needsApproval").all {item[it]==JsonPrimitive(false)}
    private fun uncertainRule(call:ToolCall):ToolResult {
        ruleEffectUncertain=true
        last=null
        lastPage=null
        val receipt=buildJsonObject {
            put("navigationRuleStatus","unverified")
            put("hint","같은 동작을 다시 시도하기 전에 현재 페이지를 읽어 결과를 확인하세요.")
        }
        return ToolResult(call.id,false,receipt.toString(),
            VerificationState.UNVERIFIED,"페이지 이동 후 결과 미확인 · 같은 동작을 반복하지 않음")
    }

    private suspend fun observeMedia(call:ToolCall,rule:BrowserMediaRule,verifyAccess:suspend ()->Unit,
        mayOfferPc:Boolean):ToolResult {
        val undefined=NativeMediaFacts(null,null,null,null,null,null,null)
        if(nativeEvaluateMediaRule(rule.expression,undefined)==NativeMediaRuleResult.INVALID)
            return refused(call,"MEDIA_RULE_INVALID")
        fun nowMs()=System.nanoTime()/1_000_000
        val deadline=nowMs()+rule.waitSeconds*1_000L
        var bound:MediaWatch?=null
        var lastResult:ToolResult?=null
        while(true) {
            currentCoroutineContext().ensureActive()
            verifyAccess()
            check(enabled()){"브라우저 사용이 중지됐습니다."}
            val left=deadline-nowMs()
            if(left<=0)return lastResult?:mediaResult(call,null,"observation_timeout")
            val page=withTimeoutOrNull(minOf(4_000L,left)) {
                backend("read",buildJsonObject {put("observeMedia",true)})
            }?:return mediaResult(call,null,"observation_timeout")
            verifyAccess()
            if(!enabled())return refused(call,"RULE_SOURCE_CHANGED")
            if(page["loginRequired"]==JsonPrimitive(true))return authenticationRequired(call,
                pcSession=catalog==PcBrowserToolCatalog && page["nativeOwnerCard"]!=JsonPrimitive(true))
            if(!rulePage(page))return mediaResult(call,null,"page_unavailable")
            val media=page["media"] as? JsonObject
            val sample=media?.let(BrowserMediaSample::from)
            if(sample==null){
                val status=media?.string("status")?.takeIf {
                    it in setOf("multiple_players","player_unavailable","frame_unavailable","media_scan_limit")
                }
                mediaWatch=null
                remember(page)
                val handoff=if(status in setOf(null,"player_unavailable","frame_unavailable","media_scan_limit")&&
                    mayOfferPc&&catalog==AppBrowserToolCatalog)pcHandoff(page.string("url")) else emptyMap()
                return mediaResult(call,JsonObject(page+handoff),status?:"player_unavailable")
            }
            val url=page.string("url")
            fun MediaWatch.matches()=this.url==url&&player==sample.playerId&&epoch==sample.epoch
            if(bound!=null&&!bound.matches()) {
                mediaWatch=null
                return mediaResult(call,null,"player_changed")
            }
            val watch=bound?:mediaWatch?.takeIf {it.matches()}?:MediaWatch(url,sample.playerId,sample.epoch,BrowserMediaProgress())
            bound=watch
            mediaWatch=watch
            val observed=watch.progress.observe(sample,nowMs())
            val priorEnd=if(sample.ended&&observed.status==BrowserMediaStatus.CHECKING)completedMediaWait() else null
            val reading=if(matchesCompletedMediaWait(priorEnd,url,sample))observed.copy(status=BrowserMediaStatus.ENDED)
                else observed
            val status=reading.status
            val facts=NativeMediaFacts(
                if(status==BrowserMediaStatus.CHECKING)null else status==BrowserMediaStatus.PLAYING,
                if(sample.ended&&status!=BrowserMediaStatus.ENDED)null else status==BrowserMediaStatus.ENDED,
                sample.paused,sample.readyState<3&&!sample.paused&&!sample.ended&&!sample.seeking&&reading.advancing!=true,
                sample.seeking,reading.advancing,sample.durationMs!=null,
            )
            val result=nativeEvaluateMediaRule(rule.expression,facts)
            val remainingBudget=deadline-nowMs()
            remember(page)
            lastResult=mediaResult(call,page,status.name.lowercase(Locale.ROOT),reading,result)
            if(result==NativeMediaRuleResult.MATCHED||status in setOf(BrowserMediaStatus.ENDED,
                    BrowserMediaStatus.PAUSED,BrowserMediaStatus.SEEKING)||remainingBudget<=0||
                sample.ended&&status==BrowserMediaStatus.CHECKING){
                return lastResult
            }
            delay(nativeLessonProbeDelayMs(reading.remainingSeconds?.toUInt(),remainingBudget.toUInt()).toLong())
        }
    }

    private fun mediaResult(call:ToolCall,page:JsonObject?,status:String,reading:BrowserMediaReading?=null,
        ruleResult:NativeMediaRuleResult=NativeMediaRuleResult.UNKNOWN):ToolResult {
        val evidence=buildJsonObject {
            put("playbackStatus",status)
            put("mediaRuleResult",ruleResult.name.lowercase(Locale.ROOT))
            reading?.let {
                put("positionMs",it.sample.positionMs)
                put("playerSignature",it.sample.playerId+":"+it.sample.epoch)
                it.sample.durationMs?.let {duration->put("durationMs",duration)}
                it.remainingSeconds?.let {seconds->
                    put("remainingPlaybackSeconds",seconds)
                    put("estimatedEndEpochMillis",System.currentTimeMillis()+seconds*1000L)
                }
            }
        }
        val result=JsonObject(page.orEmpty()+("playbackEvidence" to evidence))
        return ToolResult(call.id,true,compact(result),VerificationState.VERIFIED,"브라우저 재생 상태 관찰 · $status")
    }

    private suspend fun recoverPublicPage(call:ToolCall,url:String,pcFallback:BrowserBackend?):ToolResult? {
        if(pcFallback==null)return null
        val recovered=try {
            withTimeoutOrNull(40_000){pcFallback("open",buildJsonObject{put("url",url)})}
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){null}
        if(recovered?.get("loginRequired")==JsonPrimitive(true))return authenticationRequired(call,pcSession=true)
        recovered?.string("error")?.takeIf { it in setOf("HTTP_403","HTTP_404","PAGE_CONTENT_UNAVAILABLE") }
            ?.let { return refused(call,it) }
        if(recovered==null||!readablePage(url,recovered))return null
        recoveredTarget=url
        // Reobserve the bound URL. The PC result never supplies a handset action target.
        val handoff=pcHandoff(url)
        return ToolResult(call.id,true,compact(JsonObject(recovered-setOf("snapshotId","elements")+handoff),"PC 백그라운드 브라우저"),
            VerificationState.VERIFIED,"같은 공개 페이지를 PC 백그라운드 브라우저에서 읽음")
    }

    private fun pcHandoff(url:String):Map<String,JsonElement> {
        if(ruleEffectUncertain||ruleRecoveryBlocked||!fallbackUrlAllowed(url)||
            (initialOrigin!=null&&initialOrigin!=origin(url)))return emptyMap()
        return mapOf(
            "pcHandoffUrl" to JsonPrimitive(url),
            "handoffNote" to JsonPrimitive("공개 페이지는 open_pc_browser_page로 새로 열고 PC에서 다시 확인할 수 있습니다. 휴대폰의 로그인이나 동작 상태는 전달되지 않습니다.")
        )
    }

    private fun authenticationRequired(call:ToolCall,shown:Boolean=false,pcSession:Boolean=catalog==PcBrowserToolCatalog,
        authOrigin:String?=null):ToolResult {
        last=null
        lastPage=null
        recoveredTarget=null
        val noChange=call.name!=catalog.action
        val code=if(pcSession)PC_AUTH_REQUIRED else PHONE_AUTH_REQUIRED
        return ToolResult(call.id,false,buildJsonObject {
            put("error",code)
            if(pcSession){
                (authOrigin?:initialOrigin)?.let{put("pcBrowserOrigin",it)}
                put("hint","PC 브라우저가 별도 로그인을 요구해요. 사이트가 지원하는 휴대폰 승인 방법을 확인하세요. 휴대폰의 기존 로그인 상태는 PC로 전달되지 않아요.")
            }else{
                put("phoneBrowserVisible",shown)
                (authOrigin?:initialOrigin)?.let{put("phoneBrowserOrigin",it)}
                put("hint","인증은 휴대폰의 집합 앱 브라우저에서 직접 진행해 주세요. 로그인이나 인증값을 채팅에 입력할 필요가 없습니다.")
            }
        }.toString(),if(noChange)VerificationState.FAILED else VerificationState.UNVERIFIED,
            code,effectNotApplied=noChange)
    }

    private suspend fun refreshAfterStaleAction(call:ToolCall,canRead:Boolean,verifyAccess:suspend ()->Unit):ToolResult {
        val previous=last
        last=null
        lastPage=null
        val failure=refused(call,"SNAPSHOT_STALE")
        if(!canRead||pcApprovalOutcomeUncertain||previous==null)return failure
        val source=origin(previous.second)?:return failure
        val page=try{
            verifyAccess()
            backend("read",buildJsonObject {}).also { verifyAccess() }
        }
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){return failure}
        if(!enabled()||!rulePage(page)||origin(page.string("url"))!=source||
            page["loginRequired"]!=JsonPrimitive(false))return failure
        remember(page)
        val ref=call.arguments.string("ref")
        val oldField=previous.third[ref]
        if(call.arguments.string("action")=="type"&&call.arguments.string("snapshotId")==previous.first&&
            page.string("url")==previous.second&&oldField?.routineInput==true&&oldField.label.isNotBlank()&&
            WebAgentPolicy.safeText(call.arguments.string("text"))&&previous.third.values.count{it==oldField}==1){
            val latest=last
            val target=latest?.third?.entries?.singleOrNull { it.value==oldField }
            if(latest!=null&&target!=null){
                val rebound=call.copy(arguments=JsonObject(call.arguments+mapOf(
                    "snapshotId" to JsonPrimitive(latest.first),"ref" to JsonPrimitive(target.key))))
                return execute(rebound,canRefreshPage=false,verifyRuleAccess=verifyAccess)
            }
        }
        val response=buildJsonObject {
            put("error","SNAPSHOT_STALE")
            put("hint","이전 버튼은 누르지 않았어요. 같은 사이트를 새로 읽었어요. 현재 화면에서 목표에 맞는 항목을 다시 선택하세요.")
            put("currentPage",Json.parseToJsonElement(compact(page)))
        }
        return failure.copy(content=response.toString(),verificationSummary=PC_STALE_ACTION_READBACK)
    }

    private fun refused(call:ToolCall,error:String,shown:Boolean?=null,attemptedControl:String?=null)=ToolResult(call.id,false,
        browserFailure(error,shown,attemptedControl),
        VerificationState.FAILED,when(error){
            "KORAIL_LOOKUP_BLOCKED" -> "코레일 열차 조회 대신 서비스 이용 안내가 열렸어요."
            "SRT_LOOKUP_BLOCKED" -> "SRT가 PC 자동 조회를 제한했어요."
            else -> "$where 거부 · $error"
        },effectNotApplied=true)
    private fun browserFailure(error:String,shown:Boolean?=null,attemptedControl:String?=null,navigationError:String?=null)=buildJsonObject {
        put("error",error)
        put("hint",hint(navigationError?.takeIf { it in setOf("EXTERNAL_POPUP","AMBIGUOUS_POPUP","POPUP_CONNECTION_LOST") } ?: error))
        if(error in setOf("KORAIL_LOOKUP_BLOCKED","SRT_LOOKUP_BLOCKED")) {
            put("officialTimetableUrl","https://www.korail.com/ticket/reserve/train-timeTable")
            put("officialTimetableAlternatives", JsonArray(listOf(
                JsonPrimitive("https://www.srail.or.kr/cms/archive.do?pageId=TK0402050000"),
                JsonPrimitive("https://info.korail.com/info/contents.do?key=857")
            )))
            put("liveAvailabilityVerified", false)
        }
        shown?.let { put("phoneBrowserVisible",it) }
        attemptedControl?.trim()?.take(60)?.takeIf(String::isNotBlank)?.let { put("attemptedControl",it) }
        navigationError?.takeIf { it in setOf("PAGE_TIMEOUT","PAGE_UNREACHABLE","HTTP_ERROR","TLS_ERROR","HTTPS_REQUIRED","NAVIGATION_BLOCKED","EXTERNAL_POPUP","AMBIGUOUS_POPUP","POPUP_CONNECTION_LOST","PAGE_CONTENT_UNAVAILABLE","HTTP_403","HTTP_404") }
            ?.let { put("navigationError",it) }
    }.toString()

    private fun hint(code:String)=when(code){
        "SNAPSHOT_STALE"->"페이지가 바뀌었습니다. ${catalog.read}로 다시 읽은 뒤 새 snapshotId와 ref를 사용하세요."
        "FIELD_READ_ONLY"->"이 칸은 직접 입력할 수 없어요. 옆의 선택 버튼을 열어 항목을 고른 뒤 다시 확인해 주세요."
        "EXTERNAL_POPUP"->"다른 사이트의 새 창이 열렸어요. 그 창은 이 작업에서 확인할 수 없어 같은 버튼을 다시 누르지 않고 원래 사이트에서 결과를 확인해야 해요."
        "AMBIGUOUS_POPUP"->"새 창이 여러 개 열려 어느 창에 결과가 있는지 확인하지 못했어요. 같은 버튼을 다시 누르기 전에 원래 사이트에서 결과를 확인해 주세요."
        "POPUP_CONNECTION_LOST"->"다음 화면을 확인하지 못했어요. 같은 버튼을 다시 누르기 전에 원래 사이트에서 처리 내역을 확인해 주세요."
        "HTTP_404"->"이 주소의 페이지를 찾지 못했어요. 같은 주소를 반복해서 열지 말고 공식 메뉴나 최신 안내를 확인해 주세요."
        "PAGE_CONTENT_UNAVAILABLE"->"페이지는 열렸지만 읽을 본문이나 선택할 버튼이 보이지 않아요. 공식 사이트의 다른 페이지나 앱에서 이어갈 수 있는지 확인해 주세요."
        "HTTP_403"->"사이트가 이 브라우저의 접속을 거절했어요. 공식 앱이나 사이트 연결에서 직접 열 수 있는지 확인해 주세요."
        "SEOUL_RESERVATION_ACCESS_REDIRECT"->"서울시 예약 상세 대신 접속 제한 안내가 열렸어요. 검색에서 찾은 내용까지만 확인됐어요. 공식 사이트에 공개된 다른 안내를 찾아보세요."
        "KORAIL_LOOKUP_BLOCKED","SRT_LOOKUP_BLOCKED"->"열차 조회를 확인할 수 없어요. 같은 조회를 반복하지 말고 날짜·역·인원을 유지해 허용된 공개 읽기로 별도 공식 시간표를 확인하세요. 적용일과 해당 구간의 실제 표를 읽은 경우에만 시각을 안내하세요. 파일 목록만 읽었으면 그 사실과 공식 링크를 알려주세요. 실시간 좌석·운임·예매 상태는 확인되지 않았어요."
        "FIELD_NOT_ALLOWED","TEXT_NOT_ALLOWED"->"로그인·결제·인증은 휴대폰에서 소유자가 직접 진행해야 합니다."
        "URL_NOT_ALLOWED"->"공개 http(s) 웹페이지만 열 수 있습니다."
        "APPROVAL_MISMATCH"->"승인한 대상과 현재 페이지가 다릅니다. 다시 읽고 다시 요청하세요."
        "ELEMENT_OBSCURED"->"다른 화면 요소가 버튼을 가리고 있거나 버튼을 누를 수 없는 상태입니다. 페이지를 다시 읽고 팝업이나 가림 상태를 확인하세요."
        "ELEMENT_UNAVAILABLE"->"그 항목을 사용할 수 없어요. 현재 화면을 다시 확인해 주세요."
        "OPTION_UNKNOWN"->"선택지를 하나로 확인할 수 없어요. 같은 이름이 여러 개거나 선택할 수 없는 상태일 수 있어요."
        "PAGE_TIMEOUT"->"페이지 응답이 늦습니다. 다시 읽어 보세요."
        "PUBLIC_SEARCH_LOGIN_WALL"->"이 검색 페이지가 로그인 화면으로 이동했어요. 사용자에게 로그인을 요청하지 말고, 허용된 search_web(국내 장소는 naver_places) 또는 상품의 search_shopping과 다른 공개 출처로 이어가세요."
        "BROWSER_WORK_PAGE_CHANGED"->"이 작업의 페이지가 닫혔거나 다른 화면으로 바뀌었어요. 저장된 원래 주소에서 다시 확인해 주세요."
        "BROWSER_OWNER_BUSY"->"다른 작업의 인증 화면이 열려 있어요. 공개 검색 도구는 계속 사용할 수 있어요."
        "PAYMENT_OWNER_REQUIRED"->"휴대폰의 공식 결제 화면에서 직접 진행해 주세요. 결제 결과는 아직 확인되지 않았어요."
        "RECENT_CREDENTIAL_VISIBLE","PAGE_SECURITY_CHECK_INCOMPLETE"->"보호할 내용이 있을 수 있어 이 화면을 읽거나 내보내지 않았어요. 휴대폰에서 다음 화면을 직접 확인해 주세요."
        "PAGE_UNREACHABLE","HTTP_ERROR"->"사이트가 응답하지 않습니다. 주소나 연결을 확인하세요."
        "TLS_ERROR"->"사이트의 보안 연결을 확인하지 못했습니다."
        "PC_RECOVERY_UNAVAILABLE"->"현재 요청에서 같은 페이지의 새 조회 결과를 확인하지 못했습니다."
        "TRANSACTION_READBACK_REQUIRED"->"앞선 결제·주문·예약 결과가 확인되지 않았어요. 처리 내역이나 영수증을 먼저 조회해 주세요."
        "ACTION_OUTCOME_UNKNOWN"->"동작이 실행됐는지 확인되지 않았습니다. 다시 실행하기 전에 페이지에서 결과를 확인하세요."
        "RULE_SOURCE_CHANGED","RULE_LINK_UNPROVEN"->"같은 링크와 새 확인 문구를 증명하지 못해 이동하지 않았습니다. 현재 페이지를 다시 읽어 주세요."
        "RULE_EFFECT_PENDING"->"앞선 동작의 결과를 먼저 읽어 확인해 주세요."
        "MEDIA_RULE_INVALID"->"허용된 재생 상태와 논리 연산자만 사용해 읽기 조건을 다시 작성하세요."
        else->"브라우저 요청이 거부됐습니다."
    }

    internal fun requirePdfRef(snapshotId:String,ref:String) {
        val page=lastPage
        check(enabled() && catalog==AppBrowserToolCatalog && page!=null && page.string("snapshotId")==snapshotId &&
            page["elements"]?.jsonArray?.any{it.jsonObject.string("ref")==ref && it.jsonObject["sessionPdf"]==JsonPrimitive(true)}==true) {
            "현재 요청에서 확인한 PDF 링크가 아니에요."
        }
    }

    private fun remember(result:JsonObject){
        val id=result["snapshotId"]?.jsonPrimitive?.contentOrNull?:run{last=null;lastPage=null;return}
        lastPage=result
        val elements=result["elements"]?.jsonArray.orEmpty().mapNotNull{item->runCatching{
            val e=item.jsonObject
            val field=WebAgentPolicy.Element(e.string("ref"),e.string("tag"),type=e.string("type"),
                label=e.string("label"),editable=e["editable"]==JsonPrimitive(true))
            val routineInput=e["disabled"]==JsonPrimitive(false)&&e["sensitive"]==JsonPrimitive(false)&&
                e["needsApproval"]==JsonPrimitive(false)&&WebAgentPolicy.isRoutineInput(field)
            e.getValue("ref").jsonPrimitive.content to Element(field.label,field.tag,field.type,
                e["needsApproval"]?.jsonPrimitive?.booleanOrNull==true,routineInput)
        }.getOrNull()}.toMap()
        last=Triple(id,result["url"]?.jsonPrimitive?.content.orEmpty(),elements)
    }

    /** Bounded model view: page text plus one line per element. */
    private fun compact(result:JsonObject,browser:String=where):String=buildJsonObject{
        listOf("verifiedCompletedCourseTitle","playbackEvidence","snapshotId","url","title","loginRequired","phoneBrowserVisible","truncated","note","evidence","performed","pageChanged","publicNavigationReadback","respondentDraft","formReopened","externalHandoffBlocked","handoffNote","pcHandoffUrl","blocked","message","navigationRuleStatus","navigation")
            .forEach{key->result[key]?.let{put(key,it)}}
        if(browser==where && rulePage(result) && result["elements"] is JsonArray){
            val eligible=ruleElements(result).take(120).count {
                it["sessionPdf"]==JsonPrimitive(true)||it["sameSessionPdf"]==JsonPrimitive(true)
            }
            put("sameSessionPdfCount",eligible)
        }
        put("browser",browser)
        put("text",result["text"]?.jsonPrimitive?.content.orEmpty().take(6000))
        put("elements",JsonArray(result["elements"]?.jsonArray.orEmpty().take(120).mapNotNull{item->runCatching{
            val e=item.jsonObject
            val flags=listOfNotNull(e["type"]?.jsonPrimitive?.content?.takeIf{it.isNotBlank()},
                e.string("role").takeIf {it in setOf("radio","checkbox","listbox","combobox","option")},
                e.string("groupLabel").take(120).takeIf{it.isNotBlank()}?.let{"question:$it"},
                (e["checked"] as? JsonPrimitive)?.booleanOrNull?.let{if(it)"selected" else "not-selected"},
                "same-session-pdf".takeIf{e["sessionPdf"]==JsonPrimitive(true)||e["sameSessionPdf"]==JsonPrimitive(true)},
                "needs-owner-approval".takeIf{e["needsApproval"]?.jsonPrimitive?.booleanOrNull==true},
                "owner-only-field".takeIf{e["sensitive"]?.jsonPrimitive?.booleanOrNull==true},
                "read-only".takeIf{e["readOnly"]==JsonPrimitive(true)},
                "disabled".takeIf{e["disabled"]?.jsonPrimitive?.booleanOrNull==true},
                "recoverable-link".takeIf{e.string("ruleHref").isNotBlank()},
                "below-viewport".takeIf{e.string("position")=="below_viewport"},
                e.string("nearby").take(144).takeIf{it.isNotBlank()}?.let{"row:$it"},
                e["options"]?.jsonArray?.joinToString("/"){o->o.jsonPrimitive.content}?.let{"options:"+it.take(300)})
            JsonPrimitive("${e.getValue("ref").jsonPrimitive.content}|${e["tag"]?.jsonPrimitive?.content}|${e["label"]?.jsonPrimitive?.content.orEmpty()}"+
                if(flags.isEmpty())"" else "|"+flags.joinToString(","))
        }.getOrNull()}))
        put("dataOnly",true)
    }.toString()
}

internal const val PC_DESTINATION_OBSERVED = "PC에서 대상 페이지 도착 확인"
/** The form entry may be reopened once after a confirmed loss, while the reply is still read-only. */
internal class PcFormReadRecovery {
    private var reopenAvailable = true

    fun beforeRequest(operation: String) {
        if (operation == "act" || operation == "open") reopenAvailable = false
    }

    fun onResponse(operation: String, result: JsonObject): Boolean {
        if (!reopenAvailable || operation != "read" ||
            result["error"] != JsonPrimitive("BROWSER_WORK_SESSION_GONE")) return false
        reopenAvailable = false
        return true
    }
}

internal const val PC_FORM_DRAFT_OBSERVED = "설문 작성 화면에서 변경 확인"

internal fun respondentFormId(url:String?):String? {
    val uri=url?.let {runCatching {URI(it)}.getOrNull()}?:return null
    if(uri.scheme!="https"||uri.host!="docs.google.com"||uri.port !in setOf(-1,443)||uri.rawUserInfo!=null)return null
    return Regex("/forms/(?:u/[0-9]+/)?d/e/([A-Za-z0-9_-]+)/+(?:viewform|formResponse)").matchEntire(uri.rawPath)?.groupValues?.get(1)
}

internal fun pcFormDraftObserved(call:ToolCall,page:JsonObject):Boolean {
    if(call.name!=PcBrowserToolCatalog.ACTION||
        page["respondentDraft"]!=JsonPrimitive(true)||page["loginRequired"]!=JsonPrimitive(false)||page.containsKey("error")||page["blocked"]==JsonPrimitive(true))return false
    val performed=page["performed"] as? JsonObject?:return false
    if(performed["action"]!=call.arguments["action"]||call.arguments["ref"]==null||performed["ref"]!=call.arguments["ref"]||
        (page["snapshotId"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()||respondentFormId((page["url"] as? JsonPrimitive)?.contentOrNull)==null)return false
    return when(page["formDraftReadback"]) {
        JsonPrimitive("section"),JsonPrimitive("choice")->performed["action"]==JsonPrimitive("click")&&page["snapshotId"]!=call.arguments["snapshotId"]
        JsonPrimitive("field")->performed["action"]==JsonPrimitive("type")&&performed["valueVerified"]==JsonPrimitive(true)
        else->false
    }
}
internal const val PC_STALE_ACTION_READBACK = "이전 버튼은 누르지 않음 · 현재 페이지 다시 확인"
private val destinationIdFields=setOf("courseid","lessonid","productid","roomid","itemid","vendoritemid","bookingid")

/** A host observation of a destination, not proof that an order or other task completed. */
internal fun pcNavigationDestination(call:ToolCall,page:JsonObject):String? {
    if(call.name!=PcBrowserToolCatalog.OPEN && call.name!=PcBrowserToolCatalog.ACTION)return null
    if(page["loginRequired"]!=JsonPrimitive(false) || page["blocked"]==JsonPrimitive(true) ||
        page["externalHandoffBlocked"]==JsonPrimitive(true) || page["error"]!=null)return null
    fun text(key:String)=(page[key] as? JsonPrimitive)?.takeIf {it.isString}?.content
    if(text("snapshotId").isNullOrBlank() || text("text").isNullOrBlank())return null
    val url=text("url")?:return null
    val uri=runCatching {URI(url).normalize()}.getOrNull()?:return null
    if(!uri.scheme.equals("https",ignoreCase=true) || uri.port !in setOf(-1,443) || uri.rawUserInfo!=null || !WebAgentPolicy.urlAllowed(url))return null
    val host=uri.host?.lowercase(Locale.ROOT)?:return null
    val path=uri.rawPath.orEmpty().ifEmpty {"/"}
    if(call.name==PcBrowserToolCatalog.OPEN) {
        val requested=(call.arguments["url"] as? JsonPrimitive)?.content?:return null
        val target=runCatching {URI(requested).normalize()}.getOrNull()?:return null
        if(!target.scheme.equals("https",ignoreCase=true) || !host.equals(target.host,ignoreCase=true) ||
            target.rawUserInfo!=null || target.port !in setOf(-1,443) || target.rawPath.orEmpty().ifEmpty {"/"}!=path ||
            target.rawQuery!=uri.rawQuery || target.rawFragment!=uri.rawFragment)return null
    } else if(call.arguments["action"]!=JsonPrimitive("click") || page["publicNavigationReadback"]!=JsonPrimitive(true))return null
    // Keep stable object identifiers in the digest input. A session ID on an unrelated site
    // or an arbitrary tracking parameter must not turn a reload into a new milestone.
    val keys=if(host in setOf("kairb.org","www.kairb.org") && path.startsWith("/cme/"))
        destinationIdFields+"sid" else destinationIdFields
    val identifiers=uri.rawQuery.orEmpty().split('&').mapNotNull { part->
        val key=part.substringBefore('=').lowercase(Locale.ROOT)
        if(key in keys)key to part.substringAfter('=',"") else null
    }.groupBy({it.first},{it.second}).toSortedMap().mapNotNull { (key,values)->
        val value=values.singleOrNull()?:return@mapNotNull null
        if(value.length in 1..20 && value.all {it in '0'..'9'}) "$key=$value" else null
    }
    return host+path+if(identifiers.isEmpty())"" else identifiers.joinToString("&",prefix="?")
}

internal fun matchesCompletedMediaWait(wait:WaitCondition.MediaEnd?,url:String,sample:BrowserMediaSample):Boolean =
    wait!=null&&wait.pageUrl==url&&wait.playerSignature==sample.playerId+":"+sample.epoch&&
        sample.ended&&!sample.seeking&&sample.durationMs?.let {sample.positionMs in maxOf(0L,it-250)..it+250}==true
