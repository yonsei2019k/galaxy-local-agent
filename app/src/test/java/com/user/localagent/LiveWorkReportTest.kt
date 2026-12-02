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
