package com.user.localagent

import com.user.localagent.core.PcBrowserToolCatalog
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import com.user.localagent.ui.UiRunActivityEvent
import com.user.localagent.ui.UiWorkEvidence
import com.user.localagent.ui.UiWorkEventKind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LiveWorkReportTest {
    @Test fun longPublicAnswerPreviewAndReaderPagesRoundTripWithoutSplittingEmojiOrExposingMarkers() {
        val prefix="휴대폰 도구로 확인하지 않고 클라우드 모델이 생성한 답변입니다. 기기 자료나 현재 시각을 조회한 근거는 없습니다."
        val original="a".repeat(CHAT_PREVIEW_LENGTH-1)+"🙂"+"🙂".repeat(4000)+"\n끝"
        val marked=prefix+"\n"+original+GoalPdfEmail.MARKER+"[[file:test.pdf]]"
        val body=publicChatBody(marked,true,listOf("test.pdf"))
        assertEquals(original,body)
        assertEquals(prefix,publicChatBody(prefix,false,emptyList()))
        val preview=chatPreview(body)
        assertEquals(CHAT_PREVIEW_LENGTH-1,preview.length)
        assertFalse(preview.last().isHighSurrogate())
        val pages=fullChatPageOffsets(body).zipWithNext{start,end->body.substring(start,end)}
        assertEquals(body,pages.joinToString(""))
        assertTrue(pages.all{it.length in 1..4000&&!it.first().isLowSurrogate()&&!it.last().isHighSurrogate()})
    }

    @Test fun expandedHistoryUsesPublicEvidenceAndTheActualResultTime() {
        val events=listOf(
            UiRunActivityEvent("opening",UiWorkEventKind.PLAN,"할 일",ownerPlan=true,reportDetail="문서를 확인할게요."),
            UiRunActivityEvent("tick",UiWorkEventKind.CONTEXT,"engine tick"),
            UiRunActivityEvent("answer",UiWorkEventKind.ANSWER,"답 저장함"),
            UiRunActivityEvent("receipt",UiWorkEventKind.VERIFICATION,"duplicate receipt"),
            UiRunActivityEvent("tool",UiWorkEventKind.TOOL,"문서 읽기",at=10L,evidence=UiWorkEvidence.VERIFIED,resultAt=14L),
            UiRunActivityEvent("consent",UiWorkEventKind.CONTEXT,"허락 기다리는 중",evidence=UiWorkEvidence.PENDING,approval=true))
        val activity=com.user.localagent.ui.UiRunActivity("run","room","message","completed",events=events,
            hasOlder=true,publicGoal="기록 확인")
        val report=buildJsonObject {putWorkHistory(activity)}
        assertEquals(listOf("opening","tool","consent"),report.getValue("evidence").jsonArray.map {it.jsonObject.getValue("id").jsonPrimitive.content})
        assertEquals(14L,report.getValue("evidence").jsonArray[1].jsonObject.getValue("at").jsonPrimitive.long)
        assertEquals("running",report.getValue("evidence").jsonArray.last().jsonObject.getValue("state").jsonPrimitive.content)
        assertEquals("기록 확인",report.getValue("liveReport").jsonObject.getValue("goal").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true),report["historyHasEarlier"])
        assertNull(report["goalVerified"])
        assertEquals(JsonPrimitive(true),buildJsonObject {putWorkHistory(activity.copy(goalVerified=true))}["goalVerified"])
    }

    @Test fun compactSnapshotKeepsTheOpeningAndRecentResultsAndCanRevealAllLoadedSteps() {
        val plans=(1..10).map {UiRunActivityEvent("plan$it",UiWorkEventKind.PLAN,"계획",ownerPlan=true,reportDetail="계획 $it")}
        val actions=(1..30).map {UiRunActivityEvent("result$it",UiWorkEventKind.TOOL,"읽기",at=it.toLong(),evidence=UiWorkEvidence.VERIFIED)}
        val run=com.user.localagent.ui.UiRunActivity("r","t","m","completed",events=plans+actions)
        val compact=buildJsonObject{putWorkHistory(run)}
        fun ids(report:JsonObject)=report.getValue("evidence").jsonArray.map{it.jsonObject.getValue("id").jsonPrimitive.content}
        assertEquals(plans.take(8).map{it.id}+actions.takeLast(12).map{it.id},ids(compact))
        assertTrue(hasMorePublicSteps(run))
        assertTrue(compact.getValue("historyHasEarlier").jsonPrimitive.boolean)
        val expanded=buildJsonObject{putWorkHistory(run,true)}
        assertEquals((plans+actions).map{it.id},ids(expanded))
        assertNull(expanded["historyHasEarlier"])
        assertTrue(buildJsonObject{putWorkHistory(run.copy(hasOlder=true),true)}.getValue("historyHasEarlier").jsonPrimitive.boolean)
    }

    @Test fun browserReportNeverPromotesAnUncertainActionOrCopiesPageText() {
        val missing=ToolResult("call",false,"""{"error":"HTTP_404"}""",VerificationState.FAILED,effectNotApplied=true)
        assertEquals("페이지를 찾지 못했어요",browserWorkReport(PcBrowserToolCatalog.OPEN,missing))
        assertNull(browserWorkReport(PcBrowserToolCatalog.ACTION,missing))
        val page=ToolResult("call",true,
            """{"title":"공식 문서","snapshotId":"new","url":"https://docs.python.org/reference?private=alpha","loginRequired":false,"text":"raw private body"}""",
            VerificationState.VERIFIED)
        assertEquals("공식 문서 · docs.python.org",browserWorkReport(PcBrowserToolCatalog.OPEN,page))
        assertNull(browserWorkReport(PcBrowserToolCatalog.OPEN,page.copy(verification=VerificationState.UNVERIFIED)))
        assertNull(browserWorkReport(PcBrowserToolCatalog.OPEN,page.copy(content=page.content.replace("false","true"))))
    }

    @Test fun planAndBoundedUpdatesOmitInternalStages() {
        val plan=UiRunActivityEvent("plan",UiWorkEventKind.PLAN,"할 일",ownerPlan=true,reportDetail="공식 문서를 찾아볼게요.")
        val hidden=UiRunActivityEvent("context",UiWorkEventKind.CONTEXT,"internal loader")
        val failure=UiRunActivityEvent("missing",UiWorkEventKind.TOOL,"페이지 열기 · 결과 받음",evidence=UiWorkEvidence.FAILED,
            reportDetail="페이지 없음 (404)")
        val verified=(1..8).map{failure.copy(id="read-$it",evidence=UiWorkEvidence.VERIFIED,reportDetail="문서 $it")}
        val report=checkNotNull(liveWorkReport(listOf(plan,hidden,failure)+verified))
        val updates=report.getValue("updates").jsonArray
        assertEquals("공식 문서를 찾아볼게요.",report.getValue("plan").jsonArray.single().jsonPrimitive.content)
        assertEquals(6,updates.size)
        assertEquals("failed",updates.first().jsonObject.getValue("state").jsonPrimitive.content)
        assertEquals("문서 8",updates.last().jsonObject.getValue("detail").jsonPrimitive.content)
        assertFalse(report.toString().contains("internal loader"))
        assertNull(liveWorkReport(listOf(hidden)))
    }

    @Test fun olderFilesDoNotHideTheLatestAttemptOrItsBlocker() {
        val saved = (1..6).map { index ->
            UiRunActivityEvent("file-$index", UiWorkEventKind.FILE, "파일 저장", evidence = UiWorkEvidence.VERIFIED)
        }
        val checked = UiRunActivityEvent("read", UiWorkEventKind.TOOL, "다시 읽기", evidence = UiWorkEvidence.VERIFIED)
        val blocked = checked.copy(id = "blocked", evidence = UiWorkEvidence.FAILED)
        val retry = checked.copy(id = "retry", evidence = UiWorkEvidence.PENDING)
        val report = checkNotNull(liveWorkReport(saved + listOf(checked, blocked, retry)))
        val ids = report.getValue("updates").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(listOf("file-5", "file-6", "read", "blocked", "retry"), ids)
    }

    @Test fun duplicatePageObservationsDoNotFillTheReport() {
        val first = UiRunActivityEvent("search", UiWorkEventKind.TOOL, "공개 웹 검색",
            evidence = UiWorkEvidence.VERIFIED)
        val repeated = (1..7).map { index ->
            first.copy(id = "page-$index", label = if (index == 1) "사이트 열기" else "사이트 조작",
                reportDetail = "직원 교육 설문 · docs.google.com")
        }
        val lines = checkNotNull(liveWorkReport(listOf(first) + repeated)).getValue("updates").jsonArray
        assertEquals(listOf("search", "page-7"), lines.map { it.jsonObject.getValue("id").jsonPrimitive.content })
    }
}
