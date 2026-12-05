package com.user.localagent

import com.user.localagent.compute.PC_FORM_DRAFT_OBSERVED
import com.user.localagent.compute.pcFormDraftObserved
import com.user.localagent.core.*
import com.user.localagent.externalagent.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class FormQuestionContinuationTest {
    @Test fun formRecoveryWaitsForConfirmedLossAndReopensOnlyOnce() {
        val recovery = com.user.localagent.compute.PcFormReadRecovery()
        val gone = buildJsonObject { put("error", "BROWSER_WORK_SESSION_GONE") }
        recovery.beforeRequest("read")
        assertFalse(recovery.onResponse("read", buildJsonObject { put("respondentDraft", true) }))
        assertFalse(recovery.onResponse("read", buildJsonObject { put("error", "BROWSER_TIMEOUT") }))
        recovery.beforeRequest("read")
        assertTrue(recovery.onResponse("read", gone))
        recovery.beforeRequest("read")
        assertFalse(recovery.onResponse("read", gone))
    }

    @Test fun formRecoveryCannotReopenAfterAnActionThatMayHaveReachedTheSite() {
        val gone = buildJsonObject { put("error", "BROWSER_WORK_SESSION_GONE") }
        for (operation in listOf("act", "open")) {
            val recovery = com.user.localagent.compute.PcFormReadRecovery()
            recovery.beforeRequest(operation)
            recovery.beforeRequest("read")
            assertFalse(recovery.onResponse("read", gone))
        }
    }
    private val root=UUID.randomUUID().toString()
    private val url="https://docs.google.com/forms/d/e/sample/formResponse"
    private val args=buildJsonObject {put("action","click");put("ref","e4");put("snapshotId","before")}
    private fun page(destination:String=url)=buildJsonObject {
        put("url",destination);put("snapshotId","after");put("loginRequired",false);put("respondentDraft",true)
        put("formDraftReadback","section");put("performed",buildJsonObject {put("action","click");put("ref","e4")})
    }
    private fun execution(index:Int,tool:String,summary:String,destination:String=url):PhoneAgentExecution {
        val id=UUID.randomUUID().toString()
        return PhoneAgentExecution(root,"binding",3,ExternalAgentProposal(id,index,tool,args,"digest","binding",3),
            ToolResult(id,true,page(destination).toString(),VerificationState.VERIFIED,summary))
    }
    private fun evidence(vararg calls:PhoneAgentExecution)=buildJsonObject {
        put("parentRunId",root);put("projectBinding","binding");put("authorityRevision",3)
        listOf("pcCalls","unresolvedCalls","preparedCalls").forEach{put(it,JsonArray(emptyList()))}
        put("phoneCalls",buildJsonArray {calls.forEach {add(buildJsonObject {
            put("callId",it.proposal.callId);put("sequence",it.proposal.sequence);put("tool",it.proposal.tool);put("state","COMPLETED")
        })}})
    }
    @Test fun onlyObservedDraftWithAllSettledReceiptsCanTakeAReply(){
        val open=execution(1,PcBrowserToolCatalog.OPEN,"opened")
        val next=execution(2,PcBrowserToolCatalog.ACTION,PC_FORM_DRAFT_OBSERVED)
        val received=evidence(open,next)
        assertEquals("sample",resumableFormId(received,listOf(open,next)))
        assertNull(resumableFormId(received,listOf(open)))
        val submit=execution(2,PcBrowserToolCatalog.ACTION,"clicked")
        val other=execution(2,PcBrowserToolCatalog.READ,"read",url.replace("/sample/","/another/"))
        for(unmatched in listOf(submit,other))assertNull(resumableFormId(evidence(open,unmatched),listOf(open,unmatched)))
        assertNull(resumableFormId(received,listOf(open,execution(2,PcBrowserToolCatalog.ACTION,PC_FORM_DRAFT_OBSERVED))))
        for(key in listOf("preparedCalls","unresolvedCalls","pcCalls"))
            assertNull(resumableFormId(JsonObject(received+(key to received.getValue("phoneCalls"))),listOf(open,next)))
    }
    @Test fun expiredBrowserCanBeFollowedByFreshEvidenceOfTheSameDraft(){
        val open=execution(1,PcBrowserToolCatalog.OPEN,"opened")
        val read=execution(2,PcBrowserToolCatalog.READ,"read")
        val expiredResult=read.result.copy(success=false,verification=VerificationState.FAILED,
            content="""{"error":"BROWSER_WORK_SESSION_GONE"}""",effectNotApplied=true)
        fun failed(execution:PhoneAgentExecution,result:ToolResult)=PhoneAgentExecution(
            root,"binding",3,execution.proposal,result.copy(id=execution.proposal.callId))
        val expired=failed(read,expiredResult)
        val next=execution(3,PcBrowserToolCatalog.ACTION,PC_FORM_DRAFT_OBSERVED)
        fun resume(vararg calls:PhoneAgentExecution)=resumableFormId(evidence(*calls),calls.toList())
        assertEquals("sample",resume(open,expired,next))
        assertEquals("sample",resume(expired,next,open))
        assertNull(resume(open,expired))
        assertNull(resume(open,expired,execution(3,PcBrowserToolCatalog.READ,"read",url.replace("/sample/","/other/"))))
        assertNull(resume(open,failed(read,expiredResult.copy(effectNotApplied=false)),next))
        val click=execution(2,PcBrowserToolCatalog.ACTION,"clicked")
        assertEquals("sample",resume(open,failed(click,expiredResult),next))
        assertNull(resume(open,failed(click,expiredResult.copy(content="""{"error":"ACTION_OUTCOME_UNKNOWN"}""")),next))
    }
    @Test fun nextReadbackIsBoundToRespondentOriginTargetAndNewSnapshot(){
        val call=ToolCall("fixture",PcBrowserToolCatalog.ACTION,args)
        assertTrue(pcFormDraftObserved(call,page()))
        assertFalse(pcFormDraftObserved(call,page(url.replace("docs.google.com","docs.google.com.example"))))
        assertFalse(pcFormDraftObserved(call,JsonObject(page()-"formDraftReadback")))
        assertFalse(pcFormDraftObserved(call,JsonObject(page()+("snapshotId" to JsonPrimitive("before")))))
        assertFalse(pcFormDraftObserved(call,JsonObject(page()+("performed" to buildJsonObject {put("action","click");put("ref","e3")}))))
    }
    @Test fun verifiedMailboxAndDocumentReadsMayLeadIntoOneRespondentDraft() {
        val open=execution(3,PcBrowserToolCatalog.OPEN,"opened")
        val next=execution(4,PcBrowserToolCatalog.ACTION,PC_FORM_DRAFT_OBSERVED)
        fun lookup(index:Int,tool:String,body:String):PhoneAgentExecution {
            val id=UUID.randomUUID().toString()
            return PhoneAgentExecution(root,"binding",3,ExternalAgentProposal(id,index,tool,
                buildJsonObject {put("id","fixture") },"digest","binding",3),ToolResult(id,true,body,VerificationState.VERIFIED,"read"))
        }
        val mail=lookup(1,"read_gmail_message","""{"id":"fixture","subject":"questionnaire"}""")
        val document=lookup(2,"read_google_document","""{"documentId":"fixture"}""")
        fun resume(vararg calls:PhoneAgentExecution)=resumableFormId(evidence(*calls),calls.toList())
        assertEquals("sample",resume(mail,document,open,next))
        assertNull(resume(mail,document))
        assertNull(resume(PhoneAgentExecution(root,"binding",3,mail.proposal,mail.result,true),document,open,next))
        assertNull(resume(PhoneAgentExecution("other-run","binding",3,mail.proposal,mail.result),document,open,next))
        assertNull(resume(PhoneAgentExecution(root,"binding",2,mail.proposal,mail.result),document,open,next))
        assertNull(resume(PhoneAgentExecution(root,"binding",3,mail.proposal,mail.result.copy(verification=VerificationState.UNVERIFIED)),open,next))
        assertNull(resume(execution(1,"create_gmail_draft","saved"),document,open,next))
        assertNull(resume(execution(1,"read_unknown_extension","read"),document,open,next))
    }
    @Test fun aVerifiedGoalReadDoesNotPreventReplyingToTheObservedSurvey(){
        val open=execution(2,PcBrowserToolCatalog.OPEN,"opened")
        val actions=(3..6).map {execution(it,PcBrowserToolCatalog.ACTION,PC_FORM_DRAFT_OBSERVED)}
        val read=execution(7,PcBrowserToolCatalog.READ,"read")
        val goal=execution(1,GoalToolCatalog.GET,"goal read")
        val calls=listOf(goal,open)+actions+read
        assertEquals("sample",resumableFormId(evidence(*calls.toTypedArray()),calls))
        val mutation=listOf(execution(1,GoalToolCatalog.UPDATE,"goal changed"))+calls.drop(1)
        assertNull(resumableFormId(evidence(*mutation.toTypedArray()),mutation))
        assertNull(resumableFormId(evidence(goal),listOf(goal)))
    }
    @Test fun recoveredPublicLookupKeepsTheVerifiedDraftEligibleForAnAnswer(){
        val missing=execution(1,"read_webpage","HTTP_STATUS_404")
        val failed=PhoneAgentExecution(root,"binding",3,missing.proposal,
            missing.result.copy(success=false,verification=VerificationState.FAILED,effectNotApplied=true))
        val alternate=execution(2,"search_web","public result")
        val open=execution(3,PcBrowserToolCatalog.OPEN,"opened")
        val draft=execution(4,PcBrowserToolCatalog.READ,"read")
        fun resume(vararg calls:PhoneAgentExecution)=resumableFormId(evidence(*calls),calls.toList())
        assertEquals("sample",resume(failed,alternate,open,draft))
        assertNull(resume(failed,alternate))
        val unclear=PhoneAgentExecution(root,"binding",3,missing.proposal,failed.result.copy(effectNotApplied=false))
        assertNull(resume(unclear,alternate,open,draft))
        val changedScope=PhoneAgentExecution(root,"binding",4,missing.proposal,failed.result)
        assertNull(resume(changedScope,alternate,open,draft))
    }

    @Test fun replyActsOnlyOnTheLatestVerifiedSnapshotOfItsOriginalDraft(){
        val read=ToolCall("read",PcBrowserToolCatalog.READ,JsonObject(emptyMap()))
        val old=ToolCall("click",PcBrowserToolCatalog.ACTION,args)
        fun actOn(id:String)=old.copy(arguments=JsonObject(old.arguments+("snapshotId" to JsonPrimitive(id))))
        fun observed(call:ToolCall,snapshot:String,destination:String=url)=ObservedToolOutcome(call,
            ToolResult(call.id,true,JsonObject(page(destination)+("snapshotId" to JsonPrimitive(snapshot))).toString(),
                VerificationState.VERIFIED,"fixture"))
        val first=observed(read,"before")
        val afterAction=observed(old,"after")
        assertTrue(mayContinueForm("sample",emptyList(),read))
        assertFalse(mayContinueForm("sample",emptyList(),old))
        assertFalse(mayContinueForm("sample",emptyList(),read.copy(arguments=buildJsonObject {
            put(PcBrowserToolCatalog.COURSE_TITLE,"fixture")
        })))
        assertTrue(mayContinueForm("sample",listOf(first),old))
        assertFalse(mayContinueForm("sample",listOf(first,afterAction),old))
        assertTrue(mayContinueForm("sample",listOf(first,afterAction),actOn("after")))
        assertFalse(mayContinueForm("sample",listOf(first,afterAction),old.copy(name=PcBrowserToolCatalog.OPEN)))
        assertFalse(mayContinueForm("sample",listOf(first),old.copy(name=AppBrowserToolCatalog.ACTION)))
        val foreign=observed(read,"foreign",url.replace("/sample/","/other/"))
        assertFalse(mayContinueForm("sample",listOf(first,foreign),actOn("foreign")))
        val unknown=afterAction.copy(result=afterAction.result.copy(success=false,verification=VerificationState.UNVERIFIED))
        assertFalse(mayContinueForm("sample",listOf(first,unknown),old))
        val reread=observed(read,"fresh")
        assertTrue(mayContinueForm("sample",listOf(first,foreign,unknown,reread),actOn("fresh")))
    }

    @Test fun aRefusedStaleActionNeedsFreshDraftEvidenceBeforeWaitingForAnotherOwnerAnswer(){
        val original=execution(1,PcBrowserToolCatalog.READ,"read")
        val attempt=execution(2,PcBrowserToolCatalog.ACTION,"attempt")
        val rejected=PhoneAgentExecution(root,"binding",3,attempt.proposal,attempt.result.copy(
            success=false,verification=VerificationState.FAILED,verificationSummary=FORM_DRAFT_RECHECK,
            effectNotApplied=true))
        val rechecked=execution(3,PcBrowserToolCatalog.READ,"read again")
        val other=execution(3,PcBrowserToolCatalog.READ,"other form",url.replace("/sample/","/other/"))
        fun resume(vararg calls:PhoneAgentExecution)=resumableFormId(evidence(*calls),calls.toList())
        assertNull(resume(original,rejected))
        assertEquals("sample",resume(original,rejected,rechecked))
        assertNull(resume(original,rejected,other))
    }

    @Test fun replyKeepsItsOwnRoomAndBrowserAcrossQueueRestore(){
        val parent=QueuedChatRequest(root,"room","branch",null,"test",ExternalAgentSettings.MODEL_ID,false,emptyList(),"message",
            capturedPcRevision=1L,allowExternalAgent=true,externalAgentRevision=3L)
        val child=parent.copy(runId=UUID.randomUUID().toString(),userMessageId="reply",text="answer",
            formReplyWorkRoot=root,formReplyId="sample")
        assertEquals(pcBrowserWorkKey(parent),pcBrowserWorkKey(QueuedChatRequest.fromJson(child.toJson())))
        assertNotEquals(pcBrowserWorkKey(parent),pcBrowserWorkKey(child.copy(branchId="other")))
        assertEquals("waiting_reply",RunStatusLabels.phaseId("paused",FORM_OWNER_INPUT))
        assertEquals("handed_off",RunStatusLabels.phaseId("paused","form_answer_received"))
    }
    @Test fun anExpiredSessionReopensOnlyItsVerifiedPublicEntry(){
        val original=QueuedChatRequest(root,"room","branch",null,"test","auto",false,emptyList(),"message")
        fun step(entry:String,state:VerificationState=VerificationState.VERIFIED)=
            HarnessStep(PcBrowserToolCatalog.OPEN,buildJsonObject {put("url",entry)},StepEvidence(PcBrowserToolCatalog.OPEN,state,"open"))
        fun reopen(entry:String,state:VerificationState=VerificationState.VERIFIED)=
            formReopenUrl(original.copy(previousSteps=listOf(step(entry,state))),"sample")
        val entry=url.replace("formResponse","viewform")
        assertEquals(entry,reopen(entry))
        assertEquals("https://forms.gle/synthetic",reopen("https://forms.gle/synthetic"))
        assertNull(reopen("$entry?edit2=fixture"))
        assertNull(reopen(url))
        assertNull(reopen(entry.replace("/sample/","/other/")))
        assertNull(reopen(entry,VerificationState.UNVERIFIED))
        assertEquals(entry,formReopenUrl(original.copy(previousSteps=listOf(step(entry),step(entry))),"sample"))
        assertNull(formReopenUrl(original.copy(previousSteps=listOf(step(entry),step(url))),"sample"))
        assertNull(formReopenUrl(original.copy(previousSteps=listOf(step(entry),step(entry,VerificationState.UNVERIFIED))),"sample"))
    }
}
