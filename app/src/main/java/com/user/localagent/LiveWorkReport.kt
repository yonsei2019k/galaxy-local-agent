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
            "HTTP_404"->"페이지 없음 (404)".takeIf {tool==PcBrowserToolCatalog.OPEN}
            "HTTP_403"->"페이지에서 접근을 거절함 (403)".takeIf {tool==PcBrowserToolCatalog.OPEN}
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
    return listOf(safeTitle,host).filter(String::isNotBlank).joinToString(" · ")
}

/** Make a small projection of the durable run. Technical rows remain available in the detail sheet. */
internal fun liveWorkReport(events:List<UiRunActivityEvent>):JsonObject? {
    val plan=events.takeWhile{it.kind!=UiWorkEventKind.TOOL}.filter{it.ownerPlan}
        .map{visibleActivityText(it.reportDetail,240)}.filter(String::isNotBlank).take(8)
    val actions=events.filter{it.kind==UiWorkEventKind.TOOL&&it.evidence!=UiWorkEvidence.NONE}
    val files=events.filter{it.kind==UiWorkEventKind.FILE&&it.evidence==UiWorkEvidence.VERIFIED}
    if(plan.isEmpty()&&actions.isEmpty()&&files.isEmpty())return null
    val selected=(actions+files).distinctBy{it.id}.let{rows->
        // Retain the first reported obstacle and recent evidence as a long job advances.
        val recent=rows.takeLast(5).mapTo(hashSetOf()){it.id}
        rows.firstOrNull{it.evidence==UiWorkEvidence.FAILED}?.let{recent.add(it.id)}
        events.filter{it.id in recent}
    }
    return buildJsonObject {
        put("plan",JsonArray(plan.map(::JsonPrimitive)))
        put("updates",buildJsonArray{selected.forEach{event->add(buildJsonObject{
            put("id",event.id);put("label",visibleActivityText(event.label.substringBefore(" · "),240))
            put("state",when(event.evidence){
                UiWorkEvidence.PENDING->"running";UiWorkEvidence.VERIFIED->"verified";UiWorkEvidence.PREPARED->"prepared"
                UiWorkEvidence.FAILED->"failed";else->"unverified"
            })
            val file=event.fileChanges.firstOrNull()?.path.orEmpty()
            put("detail",visibleActivityText(file.ifBlank{event.reportDetail},240))
        })}})
    }
}
