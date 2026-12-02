package com.user.localagent

import com.user.localagent.core.PcBrowserToolCatalog
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import com.user.localagent.core.WebAgentPolicy
import com.user.localagent.data.WorkTraceCodec
import com.user.localagent.ui.UiRunActivityEvent
import com.user.localagent.ui.UiWorkEvidence
import com.user.localagent.ui.UiWorkEventKind
import com.user.localagent.ui.visibleActivityText
import kotlinx.serialization.json.*
import java.net.URI

/** Report only the settled public browser output. Raw page bodies never go into the transcript. */
internal fun browserWorkReport(tool:String,result:ToolResult):String? {
    if(tool !in setOf(PcBrowserToolCatalog.OPEN,PcBrowserToolCatalog.READ,PcBrowserToolCatalog.ACTION))return null
    val page=runCatching{Json.parseToJsonElement(result.content).jsonObject}.getOrNull()?:return null
    if(result.verification==VerificationState.FAILED&&result.effectNotApplied){
        return when((page["error"] as? JsonPrimitive)?.contentOrNull){
            "SNAPSHOT_STALE"->"화면이 바뀌어 이전 버튼을 누르지 않음"
            "BROWSER_ACTION_REPEATED"->"같은 화면의 버튼을 다시 누르지 않음"
            "HTTP_404"->"페이지를 찾지 못했어요".takeIf {tool==PcBrowserToolCatalog.OPEN}
            "HTTP_403"->"사이트에서 접근을 허용하지 않았어요".takeIf {tool==PcBrowserToolCatalog.OPEN}
            "BROWSER_WORK_SESSION_GONE"->"사이트 연결이 끊겼어요"
            "PAGE_TIMEOUT","PAGE_NAVIGATION_FAILED"->"페이지가 열리지 않음".takeIf {tool==PcBrowserToolCatalog.OPEN}
            else->null
        }
    }
    if(!result.success||result.verification!=VerificationState.VERIFIED||result.effectNotApplied||
        page["loginRequired"]!=JsonPrimitive(false)||page["snapshotId"]==null)return null
    val url=(page["url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    if(!WebAgentPolicy.urlAllowed(url))return null
    val host=runCatching {URI(url).host}.getOrNull()?.take(100)?:return null
    val title=(page["title"] as? JsonPrimitive)?.contentOrNull.orEmpty().lineSequence().firstOrNull().orEmpty().trim()
    // A page title is site content. Keep it plain, bounded and filtered just like other trace previews.
    val safeTitle=visibleActivityText(WorkTraceCodec.redactPublicExplanation(title).take(84),84)
    if(tool==PcBrowserToolCatalog.ACTION && page["respondentDraft"]==JsonPrimitive(true)) {
        val update=when(page["formDraftReadback"]){
            JsonPrimitive("section")->"다음 설문 페이지를 열었어요"
            JsonPrimitive("field"),JsonPrimitive("choice")->"설문 답변을 입력했어요"
            else->null
        }
        if(update!=null)return update
    }
    return listOf(safeTitle,host).filter(String::isNotBlank).joinToString(" · ")
}

/** Persisted public milestones for the expanded chat record. Host-only stages and raw model text stay private. */
private const val CHAT_WORK_PREVIEW_ROWS=12
private const val CHAT_PLAN_PREVIEW_ROWS=8

private fun UiRunActivityEvent.historyKind():String?=when {
    ownerPlan->"plan"
    approval->"approval"
    kind==UiWorkEventKind.TOOL && evidence==UiWorkEvidence.PENDING->"action"
    kind==UiWorkEventKind.TOOL && evidence!=UiWorkEvidence.NONE->"result"
    kind==UiWorkEventKind.FILE && evidence==UiWorkEvidence.VERIFIED->"file"
    else->null
}

internal fun hasMorePublicSteps(activity:com.user.localagent.ui.UiRunActivity):Boolean {
    var plans=0
    var actions=0
    for(event in activity.events) {
        if(event.ownerPlan)plans++ else if(event.historyKind()!=null)actions++
        if(plans>CHAT_PLAN_PREVIEW_ROWS||actions>CHAT_WORK_PREVIEW_ROWS)return true
    }
    return false
}

internal fun JsonObjectBuilder.putWorkHistory(activity:com.user.localagent.ui.UiRunActivity,expanded:Boolean=false) {
    val public=activity.events.filter {it.historyKind()!=null}
    val recent=if(expanded)public else {
        val included=public.filterNot {it.ownerPlan}.takeLast(CHAT_WORK_PREVIEW_ROWS).mapTo(hashSetOf()){it.id}
        public.asSequence().filter{it.ownerPlan}.take(CHAT_PLAN_PREVIEW_ROWS).mapTo(included){it.id}
        public.filter{it.id in included}
    }
    if(activity.hasOlder || recent.size<public.size)put("historyHasEarlier",true)
    if(activity.loadingOlder)put("historyLoading",true)
    if(activity.goalVerified)put("goalVerified",true)
    liveWorkReport(activity.events,activity.publicGoal)?.let {put("liveReport",it)}
    put("evidence",buildJsonArray {
        for(event in recent) {
            val kind=checkNotNull(event.historyKind())
            add(buildJsonObject {
                put("id",event.id);put("kind",kind);put("label",visibleActivityText(event.label,240))
                put("detail",visibleActivityText(event.fileChanges.firstOrNull()?.path?:event.reportDetail,240))
                val state=when(event.evidence) {
                    UiWorkEvidence.NONE->null
                    UiWorkEvidence.PENDING->"running"
                    UiWorkEvidence.VERIFIED->"verified"
                    UiWorkEvidence.PREPARED->"prepared"
                    UiWorkEvidence.FAILED->"failed"
                    UiWorkEvidence.UNVERIFIED->"unverified"
                }
                state?.let{put("state",it)}
                (event.resultAt?:event.at).takeIf{it>0}?.let{put("at",it)}
            })
        }
    })
}

/** Make a small projection of the durable run. */
internal fun liveWorkReport(events:List<UiRunActivityEvent>,goal:String?=null):JsonObject? {
    val plan=events.takeWhile{it.kind!=UiWorkEventKind.TOOL}.filter{it.ownerPlan}
        .map{visibleActivityText(it.reportDetail,240)}.filter(String::isNotBlank).distinct().take(8)
    // The host supplies trace sequence order. A tool's displayed start time may predate its result.
    val rows = events.filter { event ->
        (event.kind == UiWorkEventKind.TOOL && event.evidence != UiWorkEvidence.NONE &&
            com.user.localagent.externalagent.CloudAgentFinals.quietRecallTools.none {
                ToolReportLabels.label(it)==event.label.substringBefore(" · ")
            }) ||
            (event.kind == UiWorkEventKind.FILE && event.evidence == UiWorkEvidence.VERIFIED)
    }.distinctBy { it.id }
    val distinctRows=rows.asReversed().distinctBy { event ->
        val label=event.label.substringBefore(" · ")
        val detail=event.fileChanges.firstOrNull()?.path ?: event.reportDetail
        val sameWebsite=event.evidence==UiWorkEvidence.VERIFIED && detail.isNotBlank() &&
            label in setOf("사이트 열기","사이트 화면 확인","사이트 조작","웹페이지 열기","웹페이지 읽기")
        Triple(event.evidence,if(sameWebsite)"웹사이트 확인" else label,
            detail.ifBlank { if(event.kind==UiWorkEventKind.FILE)event.id else "" })
    }.asReversed()
    if (plan.isEmpty() && rows.isEmpty() && goal.isNullOrBlank()) return null
    val recent = distinctRows.takeLast(5)
    val firstObstacle = distinctRows.firstOrNull { it.evidence == UiWorkEvidence.FAILED }
    val selected = if (firstObstacle != null && firstObstacle !in recent) listOf(firstObstacle) + recent else recent
    return buildJsonObject {
        goal?.takeIf(String::isNotBlank)?.let { put("goal",visibleActivityText(it,240)) }
        put("plan",JsonArray(plan.map(::JsonPrimitive)))
        put("updates",buildJsonArray{selected.forEach{event->add(buildJsonObject{
            put("id",event.id);put("label",visibleActivityText(event.label.substringBefore(" · "),240))
            put("state",when(event.evidence){
                UiWorkEvidence.PENDING->"running";UiWorkEvidence.VERIFIED->"verified";UiWorkEvidence.PREPARED->"prepared"
                UiWorkEvidence.FAILED->"failed";else->"unverified"
            })
            (event.resultAt?:event.at).takeIf {it>0}?.let {put("at",it)}
            val file=event.fileChanges.firstOrNull()?.path.orEmpty()
            put("detail",visibleActivityText(file.ifBlank{event.reportDetail},240))
        })}})
    }
}
