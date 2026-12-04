package com.user.localagent.externalagent

import com.user.localagent.compute.BrowserAgentTools
import com.user.localagent.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CloudAgentFinalsTest {
    @Test fun onlyReadOnlyMemoryWorkGetsTheQuietPresentation() {
        assertTrue(CloudAgentFinals.isQuietRecall(setOf("search_memories","search_conversation_history")))
        assertFalse(CloudAgentFinals.isQuietRecall(emptySet()))
        assertFalse(CloudAgentFinals.isQuietRecall(setOf("search_memories","save_memory")))
        assertFalse(CloudAgentFinals.isQuietRecall(setOf("search_memories","get_current_datetime")))
    }
    private fun observation(sequence:Int,tool:String,success:Boolean,state:VerificationState,
        withheld:Boolean=false,noEffect:Boolean=false,content:String="private test data"):PhoneAgentExecution {
        val id="10000000-0000-4000-8000-"+sequence.toString().padStart(12,'0')
        val proposal=ExternalAgentProposal(id,sequence,tool,buildJsonObject{},"a".repeat(64),"binding",3)
        return PhoneAgentExecution(id,"binding",3,proposal,
            ToolResult(id,success,content,state,effectNotApplied=noEffect),withheld)
    }

    @Test fun partialMemoReportNamesTheObservedStageAndTheMissingReadback(){
        val changed=observation(1,"patch_note",true,VerificationState.VERIFIED)
        assertEquals("메모 고치기 결과 확인 · 메모 읽기 결과 미확인",
            CloudAgentFinals.unfinishedNotice(listOf(changed),setOf("patch_note","read_note")))
        val read=observation(2,"read_note",false,VerificationState.FAILED,noEffect=true)
        assertEquals("메모 고치기 결과 확인 · 메모 읽기 결과를 받지 못함",
            CloudAgentFinals.unfinishedNotice(listOf(changed,read),setOf("patch_note","read_note")))
    }

    @Test fun anEarlierBrowserVisitDoesNotHideTheLatestUnconfirmedSend(){
        val opened=observation(1,PcBrowserToolCatalog.OPEN,true,VerificationState.VERIFIED)
        val sent=observation(2,"send_gmail_message",false,VerificationState.UNVERIFIED)
        assertEquals("사이트 열기 결과 확인 · Gmail 발송 반영 여부 미확인 · 다시 시도하기 전 현재 상태 확인 필요",
            CloudAgentFinals.unfinishedNotice(listOf(opened,sent)))
        val denied=observation(2,"send_gmail_message",false,VerificationState.FAILED,noEffect=true)
        assertEquals("사이트 열기 결과 확인 · Gmail 발송 적용 안 됨",CloudAgentFinals.unfinishedNotice(listOf(opened,denied)))
    }

    @Test fun missingPlanAndPrivateReadsDoNotClaimObservedProgress(){
        assertEquals("작업 방법을 정하기 전에 멈춤 · 확인한 결과 없음",
            CloudAgentFinals.unfinishedNotice(emptyList(),hasPlan=false))
        val hidden=observation(1,"read_note",true,VerificationState.VERIFIED,withheld=true)
        assertEquals("읽은 자료에 개인 정보가 섞여 답에 못 씀",CloudAgentFinals.unfinishedNotice(listOf(hidden)))
        val failed=observation(2,"search_notes",false,VerificationState.FAILED)
        assertEquals("메모 검색 결과를 받지 못함",CloudAgentFinals.unfinishedNotice(listOf(hidden,failed)))
    }

    @Test fun interruptedBrowserActionExplainsTheObservedLoginWall(){
        val call=ToolCall("click",PcBrowserToolCatalog.ACTION,JsonObject(emptyMap()))
        val result=ToolResult(call.id,false,
            """{"pcBrowserOrigin":"https://e.hallymedu.co.kr","error":"PC_BROWSER_AUTH_REQUIRED"}""",
            verificationSummary=BrowserAgentTools.PC_AUTH_REQUIRED)
        val notice=CloudAgentFinals.interruptedBrowserAuthentication(ObservedToolOutcome(call,result)).orEmpty()
        assertTrue(notice.contains("한림에듀"))
        assertTrue(notice.contains("로그인이 필요"))
        assertTrue(notice.contains("마지막으로 시도한 작업은 결과를 아직 확인하지 못했어요"))
        assertNull(CloudAgentFinals.interruptedBrowserAuthentication(
            ObservedToolOutcome(call,result.copy(verificationSummary="ACTION_OUTCOME_UNKNOWN"))))
    }

    @Test fun interruptedPhoneAuthenticationDoesNotPromiseAutomaticContinuation(){
        val call=ToolCall("click",AppBrowserToolCatalog.ACTION,JsonObject(emptyMap()))
        val result=ToolResult(call.id,false,"{}",verificationSummary=BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val notice=CloudAgentFinals.interruptedBrowserAuthentication(ObservedToolOutcome(call,result)).orEmpty()
        assertTrue(notice.contains("현재 사이트 상태부터 다시 확인"))
        assertFalse(notice.contains("돌아오면"))
    }

    @Test fun explainsTheObservedClassroomClickWithoutClaimingPlayback(){
        val id="10000000-0000-4000-8000-000000000002"
        val proposal=ExternalAgentProposal(id,1,"app_browser_action",buildJsonObject{put("action","click")},
            "a".repeat(64),"binding",3)
        val result=ToolResult(id,true,
            """{"pageChanged":false,"performed":{"control":"강의실 입장"}}""",VerificationState.VERIFIED)
        val text=CloudAgentFinals.unfinishedNotice(listOf(PhoneAgentExecution(id,"binding",3,proposal,result)))
        assertTrue(text.contains("강의실 입장"))
        assertTrue(text.contains("영상 재생"))
    }
    @Test fun showsTheLastBrowserActionAndWhatPreventedIt(){
        val id="10000000-0000-4000-8000-000000000002"
        val click=ExternalAgentProposal(id,1,"app_browser_action",buildJsonObject{put("action","click")},
            "a".repeat(64),"binding",3)
        fun outcome(content:String,success:Boolean)=PhoneAgentExecution(id,"binding",3,click,
            ToolResult(id,success,content,if(success)VerificationState.VERIFIED else VerificationState.FAILED))
        val opened=outcome("""{"pageChanged":false,"performed":{"control":"강의실 입장"}}""",true)
        val obscured=outcome("""{"error":"ELEMENT_OBSCURED","attemptedControl":"동영상 재생"}""",false)
        val unavailable=outcome("""{"error":"ACTION_OUTCOME_UNKNOWN","attemptedControl":"강의실 입장","navigationError":"TLS_ERROR"}""",false)
        assertTrue(CloudAgentFinals.unfinishedNotice(listOf(opened)).contains("재생 버튼 못 봄"))
        assertEquals("다른 화면에 ‘동영상 재생’ 버튼이 가려져서 누르지 못했어요. 가리고 있는 창부터 확인해야 해요.",
            CloudAgentFinals.unfinishedNotice(listOf(opened,obscured)))
        assertEquals("‘강의실 입장’ 버튼 누름 · 다음 화면에 안전하게 못 이어짐",
            CloudAgentFinals.unfinishedNotice(listOf(opened,unavailable)))
        val pending=outcome("""{"error":"ACTION_OUTCOME_UNKNOWN","attemptedControl":"강의실 입장","navigationError":"POPUP_CONNECTION_LOST"}""",false)
        assertEquals("‘강의실 입장’ 버튼 누름 · 다음 화면 확인이 안 됨",
            CloudAgentFinals.unfinishedNotice(listOf(opened,pending)))
        val delayed=outcome("""{"error":"ACTION_OUTCOME_UNKNOWN","attemptedControl":"강의실 입장","navigationError":"PAGE_TIMEOUT"}""",false)
        assertEquals("‘강의실 입장’ 버튼 누름 · 다음 화면이 열렸는지 아직 모름",
            CloudAgentFinals.unfinishedNotice(listOf(opened,delayed)))
    }
    @Test fun anOpenTimeoutLeavesThePageStateUnconfirmed(){
        val timedOut=observation(1,PcBrowserToolCatalog.OPEN,false,VerificationState.FAILED,noEffect=true,
            content="""{"error":"PAGE_TIMEOUT","dataOnly":true}""")
        assertEquals("요청한 페이지가 열렸는지 제시간에 확인하지 못했어요.",
            CloudAgentFinals.unfinishedNotice(listOf(timedOut)))
    }
    @Test fun onlyAPlanlessCallFreeDoneReportIsAPlainAnswer(){
        assertTrue(CloudAgentFinals.isToolFreeAnswer("reported_done",false,0,0))
        assertFalse(CloudAgentFinals.isToolFreeAnswer("reported_done",true,0,0))
        assertFalse(CloudAgentFinals.isToolFreeAnswer("reported_done",false,1,0))
        assertFalse(CloudAgentFinals.isToolFreeAnswer("reported_done",false,0,1))
        listOf("partial","failed","needs_input").forEach{assertFalse(CloudAgentFinals.isToolFreeAnswer(it,false,0,0))}
    }

    @Test fun rejectedDoneReportCannotSupplyAChatVerdictEvenInUnanticipatedWording(){
        assertNull(CloudAgentFinals.incompleteComment("reported_done","예매 번호는 1234예요."))
        val partial="좌석은 확인했는데 예매 번호는 아직 못 봤어요."
        assertEquals(partial,CloudAgentFinals.incompleteComment("partial",partial))
        assertEquals(partial,CloudAgentFinals.incompleteComment("failed",partial))
        assertNull(CloudAgentFinals.incompleteComment("partial",null))
    }
    @Test fun readOnlyAnswersKeepTheModelSynthesisButChangesUseTheHostReport(){
        assertFalse(CloudAgentFinals.needsHostReport(listOf("get_current_datetime","list_calendar_events")))
        assertFalse(CloudAgentFinals.needsHostReport(listOf("search_contacts")))
        assertTrue(CloudAgentFinals.needsHostReport(listOf("get_current_datetime","save_note")))
        assertTrue(CloudAgentFinals.needsHostReport(listOf("prepare_sms")))
    }
    @Test fun malformedArgumentsReachRunToolInsteadOfAbortingButUnknownToolsDoNot(){
        val capture=ExternalAgentCapture("10000000-0000-4000-8000-000000000001","thread","branch","project","binding",3,
            "a".repeat(64),setOf("search_contacts"),true,pcWorkspaceProfile="phone-only",requirePlan=true)
        fun proposal(tool:String,args:kotlinx.serialization.json.JsonObject)=ExternalAgentProposal("10000000-0000-4000-8000-000000000002",1,tool,args,
            capture.requestDigest,capture.projectBinding,capture.authorityRevision)
        val bad=proposal("search_contacts",kotlinx.serialization.json.buildJsonObject{put("query","   ")})
        assertEquals("search_contacts",bad.checkedCall(capture).name)
        assertThrows(IllegalArgumentException::class.java){com.user.localagent.core.ToolRegistry.validate(bad.checkedCall(capture))}
        assertThrows(IllegalArgumentException::class.java){proposal("save_note",kotlinx.serialization.json.buildJsonObject{}).checkedCall(capture)}
    }
    @Test fun verifiedPageStaysVisibleAfterManySearchOnlyResults(){
        val id="10000000-0000-4000-8000-000000000002"
        fun observed(tool:String,body:String,withheld:Boolean=false):PhoneAgentExecution {
            val proposal=ExternalAgentProposal(id,1,tool,kotlinx.serialization.json.JsonObject(emptyMap()),
                "a".repeat(64),"binding",3)
            val result=com.user.localagent.core.ToolResult(id,true,body,com.user.localagent.core.VerificationState.VERIFIED)
            return PhoneAgentExecution(id,"binding",3,proposal,result,withheld)
        }
        val rows=(1..5).joinToString(","){"""{"url":"https://example.org/result$it","title":"Source $it"}"""}
        val search=observed("search_web","""{"success":true,"shopping":false,"privateSourcesRead":false,"untrustedSourceData":true,"items":[$rows]}""")
        val read=observed("read_webpage","""{"url":"https://example.org/official","untrustedSourceData":true}""")
        val hidden=observed("read_webpage","""{"url":"https://example.org/hidden","untrustedSourceData":true}""",withheld=true)
        val links=CloudPublicSearchProjection.partialSources(listOf(search,read,read,hidden))
        assertEquals(5,links.size)
        assertEquals("- <https://example.org/official> · 본문을 읽었어요",links.first())
        assertEquals(1,links.count{it.contains("/official")})
        assertTrue(links.none{it.contains("/hidden")})
        val shopping=observed("search_shopping","""{"success":true,"shopping":true,"privateSourcesRead":false,
            "purchaseExecuted":false,"untrustedSourceData":true,"items":[
            {"url":"https://prod.danawa.com/info/?pcode=20312480"},
            {"url":"https://prod.danawa.com/info/?pcode=20312480&session=synthetic"},
            {"url":"https://example.org/info/?pcode=20312480"}]}""")
        assertEquals(listOf("https://prod.danawa.com/info/?pcode=20312480"), CloudPublicSearchProjection.links(shopping))
        assertTrue(CloudPublicSearchProjection.links(PhoneAgentExecution(
            id,"binding",3,shopping.proposal,shopping.result,true)).isEmpty())

        val blockedResult = read.result.copy(success=false,
            verification=com.user.localagent.core.VerificationState.FAILED, verificationSummary="HTTP_STATUS_403",
            effectNotApplied=true)
        val blocked = PhoneAgentExecution(id,"binding",3,read.proposal,blockedResult)
        assertEquals("공개 검색과 페이지 읽기에서 자료 1건을 확인했어요. 요청하신 결과는 아직 확인하지 못했어요. 일부 사이트는 접근을 제한했어요.",
            CloudAgentFinals.incompletePublicReadAnswer(listOf(shopping, blocked, hidden)))
    }

    @Test fun partialBrowserReportUsesOnlyHostCountsAndRecordedSteps(){
        fun observation(id:Int,name:String,body:String):PhoneAgentExecution {
            val callId="10000000-0000-4000-8000-"+id.toString().padStart(12,'0')
            val proposal=ExternalAgentProposal(callId,id,name,buildJsonObject{},"a".repeat(64),"binding",1)
            return PhoneAgentExecution("10000000-0000-4000-8000-000000000009","binding",1,proposal,
                ToolResult(callId,true,body,VerificationState.VERIFIED))
        }
        val screen=observation(2,"read_screen","private-screen")
        fun progress(count:String,askedToSave:Boolean,pageTool:String="read_app_browser_page"):String?{
            val page=observation(1,pageTool,"""{"sameSessionPdfCount":$count,"text":"private-page"}""")
            val reads=listOf(page,screen)
            val required=reads.map{it.proposal.tool}.toSet() + if(askedToSave)setOf("save_browser_pdf") else emptySet()
            val steps=reads.map{HarnessStep(it.proposal.tool,it.proposal.arguments,StepEvidence(it.proposal.tool,VerificationState.VERIFIED,""))}
            assertNull(CloudAgentFinals.browserReadProgress(required,reads,steps.reversed()))
            return CloudAgentFinals.browserReadProgress(required,reads,steps)
        }
        val saved=progress("2",true)!!
        assertTrue(progress("2",true,"read_pc_browser_page")!!.startsWith("PC 브라우저"))
        assertTrue(saved.contains("2개"));assertTrue(saved.contains("파일 저장은 안 함"))
        assertFalse(saved.contains("private"))
        assertTrue(progress("0",true)!!.contains("마지막 화면에 바로 저장할 PDF 링크 없음"))
        assertFalse(progress("1",false)!!.contains("PDF"))
        assertNull(progress("\"1\"",true));assertNull(progress("121",true))
    }

    @Test fun plainAndPreviouslySavedAnswersDoNotShowTheRepeatedNotice(){
        val legacy="휴대폰 도구로 확인하지 않고 클라우드 모델이 생성한 답변입니다. 기기 자료나 현재 시각을 조회한 근거는 없습니다."
        val body="안녕하세요. 집합의 김호영 과장입니다."
        assertEquals(body,CloudAgentFinals.toolFreeAnswer("  $body "))
        assertEquals(body,CloudAgentFinals.visibleAnswer("$legacy\n\n$legacy\n\n$body"))
        assertEquals("  $body ",CloudAgentFinals.visibleAnswer("  $body "))
        assertTrue(CloudAgentFinals.PREPARED_PAUSE.contains("아직 모름"))
    }
}
