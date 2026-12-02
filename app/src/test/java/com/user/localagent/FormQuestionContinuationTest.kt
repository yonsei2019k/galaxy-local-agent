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
        fun reopen(entry:String,state:VerificationState=VerificationState.VERIFIED):String? {
            val step=HarnessStep(PcBrowserToolCatalog.OPEN,buildJsonObject {put("url",entry)},StepEvidence(PcBrowserToolCatalog.OPEN,state,"open"))
            return formReopenUrl(original.copy(previousSteps=listOf(step)),"sample")
        }
        val entry=url.replace("formResponse","viewform")
        assertEquals(entry,reopen(entry))
        assertEquals("https://forms.gle/synthetic",reopen("https://forms.gle/synthetic"))
        assertNull(reopen("$entry?edit2=fixture"))
        assertNull(reopen(url))
        assertNull(reopen(entry.replace("/sample/","/other/")))
        assertNull(reopen(entry,VerificationState.UNVERIFIED))
    }
}
