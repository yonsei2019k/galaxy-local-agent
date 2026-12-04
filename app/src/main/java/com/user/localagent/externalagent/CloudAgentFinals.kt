package com.user.localagent.externalagent

import com.user.localagent.compute.BrowserAgentTools
import com.user.localagent.ToolReportLabels
import com.user.localagent.core.AppBrowserToolCatalog
import com.user.localagent.core.HarnessStep
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.PcBrowserToolCatalog
import com.user.localagent.core.ToolInterruptionPolicy
import com.user.localagent.core.ToolReadPolicy
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.*

/** Owner-facing endings of a cloud phone-agent run that are decided without new authority. */
object CloudAgentFinals {
    internal val quietRecallTools=setOf("search_memories","search_conversation_history")
    internal fun isQuietRecall(tools:Set<String>):Boolean =
        tools.isNotEmpty()&&quietRecallTools.containsAll(tools)
    const val PREPARED_PAUSE="작성 화면 열어 둠 · 보냈는지 저장했는지는 아직 모름"
    private const val LEGACY_TOOL_FREE_PREFIX="휴대폰 도구로 확인하지 않고 클라우드 모델이 생성한 답변입니다. 기기 자료나 현재 시각을 조회한 근거는 없습니다."

    /**
     * The model reported done without a plan and without any phone call: a plain answer.
     * Any recorded phone step means work happened, so the normal evidence check must decide instead.
     */
    fun isToolFreeAnswer(resultState:String,hasPlan:Boolean,phoneCalls:Int,recordedSteps:Int):Boolean=
        resultState=="reported_done"&&!hasPlan&&phoneCalls==0&&recordedSteps==0

    fun toolFreeAnswer(answer:String):String=visibleAnswer(answer).trim()

    /** A rejected completion cannot supply the chat verdict. Local receipts and checked sources still render. */
    internal fun incompleteComment(resultState:String,answer:String?):String? =
        answer?.takeIf { resultState=="partial" || resultState=="failed" }?.let(::visibleAnswer)

    internal fun incompletePublicReadAnswer(observations: Collection<PhoneAgentExecution>): String? {
        val reads = observations.filter { !it.withheldFromCloud && it.proposal.tool in ExternalAgentContract.PUBLIC_WEB_READS }
        if (reads.isEmpty()) return null
        val count = reads.count { it.result.success && it.result.verification == VerificationState.VERIFIED && !it.result.effectNotApplied }
        val refused = reads.any {
            !it.result.success && it.result.verification == VerificationState.FAILED &&
                it.result.verificationSummary in setOf("ACCESS_CHALLENGE", "HTTP_STATUS_401", "HTTP_STATUS_403", "HTTP_STATUS_418")
        }
        val result = if (count > 0) "공개 검색과 페이지 읽기에서 자료 ${count}건을 확인했어요. 요청하신 결과는 아직 확인하지 못했어요."
            else "공개 자료를 조회했지만 요청하신 결과를 확인하지 못했어요."
        return if (refused) "$result 일부 사이트는 접근을 제한했어요." else result
    }

    /** Removes the old host prefix from display and sharing without mutating saved replies. */
    fun visibleAnswer(answer: String): String {
        var body = answer
        while (body.trimStart().startsWith(LEGACY_TOOL_FREE_PREFIX)) {
            body = body.trimStart().removePrefix(LEGACY_TOOL_FREE_PREFIX).trimStart()
        }
        return body
    }

    internal val browserPageReads=setOf("read_app_browser_page","read_pc_browser_page")
    internal val browserReadTools=browserPageReads+"read_screen"

    internal fun interruptedBrowserAuthentication(outcome:ObservedToolOutcome?):String? {
        if(outcome==null||outcome.result.success||outcome.result.effectNotApplied||
            outcome.call.name !in setOf(PcBrowserToolCatalog.action,AppBrowserToolCatalog.action))return null
        val phone=when(outcome.result.verificationSummary){
            BrowserAgentTools.PHONE_AUTH_REQUIRED->true
            BrowserAgentTools.PC_AUTH_REQUIRED->false
            else->return null
        }
        val info=runCatching{Json.parseToJsonElement(outcome.result.content).jsonObject}.getOrNull()
        val field=if(phone)"phoneBrowserOrigin" else "pcBrowserOrigin"
        val host=(info?.get(field) as? JsonPrimitive)?.contentOrNull?.let { address->
            runCatching{java.net.URI(address).host}.getOrNull()
        }
        val site=when(host?.lowercase()){
            "hallymedu.co.kr","www.hallymedu.co.kr","e.hallymedu.co.kr"->"한림에듀"
            "kairb.org","www.kairb.org"->"KAIRB"
            else->"사이트"
        }
        val where=if(outcome.call.name==PcBrowserToolCatalog.action)"PC 작업 중 " else ""
        val next=if(phone)"휴대폰에 인증 화면이 보이면 직접 인증해 주세요. 작업을 이어가려면 현재 사이트 상태부터 다시 확인해야 해요."
            else "‘사이트 로그인 다시 열기’ 버튼이 보이면 눌러서 인증해 주세요."
        return "${where}${site}에서 로그인이 필요해요. 마지막으로 시도한 작업은 결과를 아직 확인하지 못했어요. $next"
    }

    internal fun unfinishedNotice(actual:Collection<PhoneAgentExecution>, required:Set<String> = emptySet(),
        hasPlan:Boolean = true):String {
        val last=actual.lastOrNull() ?: return if(hasPlan)"작업 방법을 정했지만 실행 결과를 받지 못함"
            else "작업 방법을 정하기 전에 멈춤 · 확인한 결과 없음"
        if(last.withheldFromCloud)return "읽은 자료에 개인 정보가 섞여 답에 못 씀"
        val tool=last.proposal.tool
        if(tool in PcBrowserToolCatalog.names || tool in AppBrowserToolCatalog.names){
            return when(last.result.verificationSummary) {
                BrowserAgentTools.PC_AUTH_REQUIRED->"PC 브라우저에서 따로 로그인 필요 · 휴대폰 로그인은 PC에 안 이어짐"
                BrowserAgentTools.PHONE_AUTH_REQUIRED->"사이트 로그인 필요"
                else->browserStopNotice(last)
            }
        }
        val verified=actual.filter {
            !it.withheldFromCloud && it.result.success && !it.result.effectNotApplied && it.result.verification==VerificationState.VERIFIED
        }
        val label=ToolReportLabels.label(tool)
        if(verified.lastOrNull()===last){
            val missing=required-verified.map { it.proposal.tool }.toSet()
            val remaining=missing.map(ToolReportLabels::label).distinct()
            val pending=if(remaining.isEmpty())"요청한 최종 결과는 아직 미확인"
                else "${remaining.take(2).joinToString(", ")}${if(remaining.size>2)" 등" else ""} 결과 미확인"
            return "$label 결과 확인 · $pending"
        }
        val stop=when {
            last.result.verification==VerificationState.PREPARED->"$label 준비까지 확인 · 실제 반영 여부 확인 필요"
            ToolReadPolicy.isReadOnly(tool)||ToolInterruptionPolicy.hasNoMutation(tool)->"$label 결과를 받지 못함"
            last.result.effectNotApplied->"$label 적용 안 됨"
            else->"$label 반영 여부 미확인 · 다시 시도하기 전 현재 상태 확인 필요"
        }
        return verified.lastOrNull()?.let { "${ToolReportLabels.label(it.proposal.tool)} 결과 확인 · $stop" } ?: stop
    }

    private fun browserStopNotice(last:PhoneAgentExecution):String {
        val result=last.result
        val page=runCatching {Json.parseToJsonElement(result.content).jsonObject}.getOrNull()
        fun label(field:JsonElement?)=(field as? JsonPrimitive)?.contentOrNull
            ?.filterNot(Char::isISOControl)?.trim()?.take(60)?.takeIf(String::isNotBlank)
        val isClick=last.proposal.arguments["action"]==JsonPrimitive("click")
        if(!result.success||result.verification!=VerificationState.VERIFIED){
            val target=label(page?.get("attemptedControl"))?.let { "‘$it’ 버튼" } ?: "누르려던 버튼"
            val destinationFailure=when(label(page?.get("navigationError"))){
                "POPUP_CONNECTION_LOST"->"다음 화면 확인이 안 됨"
                "PAGE_TIMEOUT"->"다음 화면이 열렸는지 아직 모름"
                "PAGE_UNREACHABLE","HTTP_ERROR"->"다음 화면이 안 열림"
                "TLS_ERROR","HTTPS_REQUIRED"->"다음 화면에 안전하게 못 이어짐"
                "NAVIGATION_BLOCKED"->"집합에서 못 여는 화면으로 가려고 함"
                else->null
            }
            if(isClick&&destinationFailure!=null)return "$target 누름 · $destinationFailure"
            return when((page?.get("error") as? JsonPrimitive)?.contentOrNull){
                "ELEMENT_OBSCURED"->"다른 화면에 ${target}이 가려져서 누르지 못했어요. 가리고 있는 창부터 확인해야 해요."
                "OPTION_UNKNOWN"->"고를 항목을 하나로 확인할 수 없었어요. 선택지의 이름을 다시 확인해야 해요."
                "ELEMENT_UNAVAILABLE"->"$target 못 찾음 · 여기서 멈춤"
                "SNAPSHOT_STALE"->"누르기 전에 화면이 바뀜 · 다음 버튼 못 봄"
                "TRANSACTION_READBACK_REQUIRED"->"앞 거래 결과를 못 봄 · 주문이나 예약 내역 확인 필요"
                "ACTION_OUTCOME_UNKNOWN"->"$target 누르는 중 페이지를 못 봄 · 눌렸는지 아직 모름"
                "PAGE_TIMEOUT"->"요청한 페이지가 열렸는지 제시간에 확인하지 못했어요."
                "TLS_ERROR","HTTPS_REQUIRED"->"사이트에 안전하게 못 이어져 페이지가 안 열림"
                "APPROVAL_MISMATCH"->"허락받은 화면이 바뀌어 $target 안 누름"
                else->if(isClick)"$target 누르다가 멈춤"
                    else "사이트 화면을 못 열거나 못 읽어 멈춤"
            }
        }
        val performed=page?.get("performed") as? JsonObject
        val clicked=label(performed?.get("control"))
        if(isClick&&page?.get("pageChanged")==JsonPrimitive(false)){
            return when(clicked?.filterNot(Char::isWhitespace)){
                "강의실입장"->"‘강의실 입장’ 누름 · 영상 플레이어나 재생 버튼 못 봄 · 영상 재생은 아직 모름"
                "학습시작하기","학습진행하기","이어듣기"->"‘$clicked’ 누름 · 다음 화면이나 영상 재생 버튼 못 찾음"
                else->if(clicked!=null)"‘$clicked’ 누름 · 화면 그대로"
                    else "버튼 누름 · 화면 그대로"
            }
        }
        val title=label(page?.get("title"))
        val nestedContent=(page?.get("navigation") as? JsonObject)?.get("hasNestedContent")==JsonPrimitive(true)
        return when {
            clicked!=null->"‘$clicked’ 누른 뒤 화면 확인함 · 다음 동작은 안 함"
            nestedContent->"사이트는 열었지만 페이지 안에 따로 들어 있는 화면의 버튼까지는 읽지 못했어요. 그 화면에 필요한 버튼이 있는지 확인해야 해요."
            title!=null->"‘$title’ 화면까지 열어 봄 · 다음 동작이나 끝 표시 못 찾음"
            else->"사이트 화면까지 열어 봄 · 다음 동작이나 끝 표시 못 찾음"
        }
    }

    /** Render only counts from the phone's structured observation. Page prose may contain private or hostile text. */
    internal fun browserReadProgress(required:Set<String>, actual:List<PhoneAgentExecution>, steps:List<HarnessStep>):String? {
        if(steps.size!=actual.size || steps.zip(actual).any { (step,local)->
                step.tool !in browserReadTools || step.tool !in required || step.tool!=local.proposal.tool ||
                    step.arguments!=local.proposal.arguments || step.evidence.state!=VerificationState.VERIFIED ||
                    step.evidence.effectNotApplied || local.withheldFromCloud || !local.result.success ||
                    local.result.verification!=VerificationState.VERIFIED || local.result.effectNotApplied
            })return null
        val last=actual.lastOrNull { it.proposal.tool in browserPageReads } ?: return null
        val count=runCatching {
            val field=Json.parseToJsonElement(last.result.content).jsonObject["sameSessionPdfCount"] as? JsonPrimitive
            field?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..120 }
        }.getOrNull() ?: return null
        return buildList {
            add(if(last.proposal.tool=="read_pc_browser_page") "PC 브라우저 페이지 읽음" else "앱 브라우저 페이지 읽음")
            if(actual.any { it.proposal.tool=="read_screen" })add("휴대폰 화면도 봄")
            if("save_browser_pdf" in required){
                add(if(count==0)"마지막 화면에 바로 저장할 PDF 링크 없음" else "마지막 화면에 바로 저장할 PDF 링크 ${count}개")
                add("파일 저장은 안 함")
            }else add("최종 결과는 아직 모름")
        }.joinToString(" · ")
    }

    /** True when an executed tool changed or handed off something; then the host report is authoritative. */
    fun needsHostReport(executedTools:Collection<String>):Boolean=executedTools.any{name->
        name in com.user.localagent.core.ActionCompletionReport.managedTools&&!com.user.localagent.core.ToolReadPolicy.isReadOnly(name)
    }
}
