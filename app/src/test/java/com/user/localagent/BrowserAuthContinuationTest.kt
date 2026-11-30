package com.user.localagent

import com.user.localagent.compute.BrowserAgentTools
import com.user.localagent.core.HarnessStep
import com.user.localagent.core.StepEvidence
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class BrowserAuthContinuationTest {
    @Test fun authenticatedResumeUsesOriginalBrowserAndRequiresFreshInspectableSnapshot() {
        val prior=step("open_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        assertEquals("read_pc_browser_page",BrowserAuthContinuation.readAfterAuth(prior))
        assertNull(BrowserAuthContinuation.readAfterAuth(step(prior.tool,VerificationState.FAILED,false,BrowserAgentTools.PHONE_AUTH_REQUIRED)))
        fun page(content:String)=com.user.localagent.core.ToolResult("read",true,content,VerificationState.VERIFIED)
        assertTrue(BrowserAuthContinuation.verifiedPage(page("""{"snapshotId":"new","loginRequired":false}""")))
        for(body in listOf("""{"snapshotId":null,"loginRequired":false}""","""{"snapshotId":"new","loginRequired":true}""",
            """{"snapshotId":"new","loginRequired":false,"blocked":true}""","""{"snapshotId":"new","loginRequired":false,"externalHandoffBlocked":true}""")){
            assertFalse(BrowserAuthContinuation.verifiedPage(page(body)))
        }
    }
    private val auth=step("open_app_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
    private fun step(tool:String,state:VerificationState,untouched:Boolean=false,note:String="fixture") =
        HarnessStep(tool,JsonObject(emptyMap()),StepEvidence(tool,state,note,effectNotApplied=untouched))

    @Test fun completedReadsAndKnownNoEffectLoginCanResumeOnce() {
        assertTrue(BrowserAuthContinuation.safeSteps(listOf(step("read_webpage",VerificationState.VERIFIED),auth)))
        assertEquals(BrowserAuthContinuation.childId("parent-a"),BrowserAuthContinuation.childId("parent-a"))
        assertNotEquals(BrowserAuthContinuation.childId("parent-a"),BrowserAuthContinuation.childId("parent-b"))
    }

    @Test fun verifiedScrollKeepsPairedTaskPageAndRequiresFreshReadAfterLogin() {
        val origin="https://www.kairb.org"
        val page="$origin/cme/cme_complete.php"
        val open=HarnessStep("open_pc_browser_page",buildJsonObject {put("url",page)},
            StepEvidence("open_pc_browser_page",VerificationState.VERIFIED,"opened"))
        val args=buildJsonObject {put("action","scroll");put("snapshotId","snapshot-1");put("direction","down")}
        val scroll=HarnessStep("act_on_pc_browser_page",args,StepEvidence("act_on_pc_browser_page",VerificationState.VERIFIED,"scrolled"))
        val read=step("read_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val steps=listOf(open,scroll,read)
        val request=QueuedChatRequest("run","thread","branch",null,"fixture","model",false,emptyList(),"user",previousSteps=steps)
        val saved=JsonObject(Json.parseToJsonElement(request.toJson()).jsonObject+
            (BrowserAuthContinuation.PC_LOGIN_ORIGIN_KEY to JsonPrimitive(origin))).toString()
        assertTrue(BrowserAuthContinuation.canReopenLogin(saved))
        assertEquals(page,BrowserAuthContinuation.pcTaskPage(saved))
        assertEquals(read.tool,BrowserAuthContinuation.readAfterAuth(read))
        for(unsafe in listOf(HarnessStep(scroll.tool,JsonObject(args+("action" to JsonPrimitive("click"))),scroll.evidence),
            HarnessStep(scroll.tool,JsonObject(args+("text" to JsonPrimitive("value"))),scroll.evidence),
            HarnessStep(scroll.tool,args,scroll.evidence.copy(state=VerificationState.UNVERIFIED)))) {
            assertFalse(BrowserAuthContinuation.safeSteps(listOf(open,unsafe,read)))
            assertNull(BrowserAuthContinuation.pcTaskFromSteps(listOf(open,unsafe,read),origin))
        }
    }

    @Test fun onlyStaleActionWithHostReadbackKeepsOriginalTaskAfterLogin() {
        val origin="https://www.kairb.org"
        val url="$origin/course/details?id=4"
        val open=HarnessStep("open_pc_browser_page",buildJsonObject {put("url",url)},
            StepEvidence("open_pc_browser_page",VerificationState.VERIFIED,"opened"))
        val call=com.user.localagent.core.ToolCall("old","act_on_pc_browser_page",
            buildJsonObject {put("action","click");put("snapshotId","expired");put("ref","e2")})
        val receipt=StepEvidence(call.name,VerificationState.FAILED,com.user.localagent.compute.PC_STALE_ACTION_READBACK,effectNotApplied=true)
        val read=step("read_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        fun history(evidence:StepEvidence)=listOf(open,HarnessStep(call,evidence),read)
        assertTrue(BrowserAuthContinuation.safeSteps(history(receipt)))
        assertEquals(url,BrowserAuthContinuation.pcTaskFromSteps(history(receipt),origin))
        for(unknown in listOf(receipt.copy(effectNotApplied=false),receipt.copy(summary="SNAPSHOT_STALE"),
            receipt.copy(summary="ACTION_OUTCOME_UNKNOWN"),receipt.copy(state=VerificationState.UNVERIFIED))) {
            assertFalse(BrowserAuthContinuation.safeSteps(history(unknown)))
            assertNull(BrowserAuthContinuation.pcTaskFromSteps(history(unknown),origin))
        }
    }

    @Test fun anotherReadOnlyAuthHandoffKeepsOriginalBrowserAndAuthority() {
        val original=QueuedChatRequest("parent","thread","branch",null,"check courses","auto",false,emptyList(),"user",
            capturedPcRevision=4L,allowExternalAgent=true,externalAgentRevision=7L)
        val first=BrowserAuthContinuation.child(original,1L)
        val second=BrowserAuthContinuation.child(first,2L)
        assertTrue(BrowserAuthContinuation.allowsOrdinaryHandoff(second))
        assertEquals(original.userMessageId,second.userMessageId)
        assertEquals(original.capturedPcRevision,second.capturedPcRevision)
        assertEquals(original.externalAgentRevision,second.externalAgentRevision)
        assertEquals(first.runId,second.browserAuthParentRunId)
        assertEquals(original.runId,second.browserWorkRootRunId)
        assertEquals(pcBrowserWorkKey(original),pcBrowserWorkKey(first))
        assertEquals(pcBrowserWorkKey(original),pcBrowserWorkKey(second))
        assertEquals(second,QueuedChatRequest.fromJson(second.toJson()))
    }

    @Test fun onlyObservedPublicLinkRestoresItsDestinationAfterLogin() {
        val origin="https://www.kairb.org"
        val url="$origin/course/public"
        val action=com.user.localagent.core.ToolCall("click","act_on_pc_browser_page",buildJsonObject {
            put("action","click");put("snapshotId","before");put("ref","e2")
        })
        val observed=com.user.localagent.core.ToolResult(action.id,true,buildJsonObject {
            put("url",url);put("text","course");put("snapshotId","after");put("loginRequired",false)
            put("publicNavigationReadback",true)
        }.toString(),VerificationState.VERIFIED,com.user.localagent.compute.PC_DESTINATION_OBSERVED)
        val proof=goalToolStepEvidence(action,observed).copy(progressDigest=observedGoalProgress(action,observed))
        val read=step("read_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val history=listOf(HarnessStep(action,proof),read)
        assertNotNull(proof.progressDigest)
        assertTrue(BrowserAuthContinuation.safeSteps(history))
        assertFalse(BrowserAuthContinuation.safeSteps(listOf(HarnessStep(action,proof.copy(progressDigest=null)),read)))
        assertNull(BrowserAuthContinuation.pcTaskFromSteps(history,origin))
        val actual=listOf(com.user.localagent.core.ObservedToolOutcome(action,observed))
        assertEquals(url,BrowserAuthContinuation.pcTaskFromSteps(history,origin,actual))
        assertNull(BrowserAuthContinuation.pcTaskFromSteps(history,"https://other.example.org",actual))
    }

    @Test fun statusTimeoutPreservesOnlyTheMatchingSettledLoginRead() {
        val stage="PC_BRIDGE_TIMEOUT_GET_SESSION_STATUS"
        assertTrue(BrowserAuthContinuation.canPauseAfterStatusTimeout(stage,"a","a",listOf(auth)))
        assertFalse(BrowserAuthContinuation.canPauseAfterStatusTimeout(stage,"b","a",listOf(auth)))
        assertFalse(BrowserAuthContinuation.canPauseAfterStatusTimeout(stage,null,null,listOf(auth)))
        assertFalse(BrowserAuthContinuation.canPauseAfterStatusTimeout("PC_BRIDGE_TIMEOUT_POST_RESULT","a","a",listOf(auth)))
        assertFalse(BrowserAuthContinuation.canPauseAfterStatusTimeout(stage,"a","a",
            listOf(step("app_browser_action",VerificationState.UNVERIFIED),auth)))
    }

    @Test fun ownerCanReopenTheLastAuthenticatedOpenFromSavedEvidence() {
        fun open(url:String)=HarnessStep(auth.tool,JsonObject(mapOf("url" to kotlinx.serialization.json.JsonPrimitive(url))),auth.evidence)
        val login=open("https://hallymedu.co.kr/new_home/My/login/?state=old")
        assertEquals("https://hallymedu.co.kr/new_home/My/login/",BrowserAuthContinuation.ownerLoginPage(listOf(login)))
        assertEquals("https://example.org/",BrowserAuthContinuation.ownerLoginPage(listOf(open("https://example.org/private?q=token"))))
        assertNull(BrowserAuthContinuation.ownerLoginPage(listOf(open("https://user@example.org/private"))))
        assertNull(BrowserAuthContinuation.ownerLoginPage(listOf(open("http://example.org/"))))
        assertNull(BrowserAuthContinuation.ownerLoginPage(listOf(login,step("read_app_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED))))
    }

    @Test fun reopenedNaverAuthUsesTheBoundServicePathWithFreshSignIn() {
        val page="https://booking.naver.com/my/reservations"
        val task="$page?reservationId=fixture&date=2026-11-26"
        val open=HarnessStep(auth.tool,JsonObject(mapOf("url" to JsonPrimitive("$task&session=old#fragment"))),auth.evidence)
        val request=QueuedChatRequest("run","thread","branch",null,"fixture","model",false,emptyList(),"user",
            previousSteps=listOf(open))
        val saved=Json.parseToJsonElement(request.toJson()).jsonObject
        fun context(observed:String)=JsonObject(saved+(BrowserAuthContinuation.NAVER_RETURN_PAGE_KEY to JsonPrimitive(observed))).toString()
        val expected=BrowserAuthContinuation.ReopenPage(page,true,task)
        assertEquals(expected,BrowserAuthContinuation.reopenPage(request.toJson()))
        assertEquals(expected,BrowserAuthContinuation.reopenPage(context("$page?state=discarded")))
        assertEquals(expected,BrowserAuthContinuation.reopenPage(context("https://mail.naver.com/")))

        val read=step("read_app_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val readOnly=Json.parseToJsonElement(request.copy(previousSteps=listOf(read)).toJson()).jsonObject
        fun readContext(observed:String)=JsonObject(readOnly+(BrowserAuthContinuation.NAVER_RETURN_PAGE_KEY to JsonPrimitive(observed))).toString()
        assertEquals(expected,BrowserAuthContinuation.reopenPage(readContext("$task&access%5Ftoken=discarded")))
        assertEquals(BrowserAuthContinuation.ReopenPage(page,true),BrowserAuthContinuation.reopenPage(readContext(page)))
        assertNull(BrowserAuthContinuation.reopenPage(readContext("https://booking.naver.com.example.org/my/reservations")))
    }

    @Test fun mutationAndUnknownReadCannotBeRetriedThroughLogin() {
        assertFalse(BrowserAuthContinuation.safeSteps(listOf(step("app_browser_action",VerificationState.VERIFIED),auth)))
        assertFalse(BrowserAuthContinuation.safeSteps(listOf(step("read_webpage",VerificationState.UNVERIFIED),auth)))
        assertFalse(BrowserAuthContinuation.safeSteps(listOf(step("open_app_browser_page",VerificationState.FAILED),auth).dropLast(1)))
    }

    @Test fun pcLoginRestoresTheObservedPublicHttpsOriginWithoutGuessingAnotherSite() {
        val read=step("read_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val request=QueuedChatRequest("run","thread","branch",null,"fixture","model",false,emptyList(),"user",previousSteps=listOf(read))
        val context=Json.parseToJsonElement(request.toJson()).jsonObject
        fun bound(origin:String)=JsonObject(context+(BrowserAuthContinuation.PC_LOGIN_ORIGIN_KEY to JsonPrimitive(origin))).toString()
        assertNull(BrowserAuthContinuation.pcLoginOrigin(request.toJson()))
        for(origin in listOf("https://hallymedu.co.kr","https://courses.example.org")){
            assertTrue(BrowserAuthContinuation.canReopenLogin(bound(origin)))
            assertEquals(origin,BrowserAuthContinuation.pcLoginOrigin(bound(origin)))
        }
        for(origin in listOf("http://courses.example.org","https://localhost","https://user@courses.example.org","https://courses.example.org/?token=x")){
            assertNull(BrowserAuthContinuation.pcLoginOrigin(bound(origin)))
        }
    }

    @Test fun pcRecoveryKeepsTheExactReadTargetAndDropsAuthenticationParameters() {
        val origin="https://courses.example.org"
        val target="$origin/course/details?reservationId=fixture&date=2026-11-26"
        val page="$target&access%5Ftoken=discarded&signature=discarded#fragment"
        val open=HarnessStep("open_pc_browser_page",buildJsonObject {put("url",page)},
            StepEvidence("open_pc_browser_page",VerificationState.VERIFIED,""))
        val read=step("read_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val request=QueuedChatRequest("run","thread","branch",null,"owner query","auto",false,emptyList(),"user")
        fun context(steps:List<HarnessStep>,observed:String?=null):String {
            val json=Json.parseToJsonElement(request.copy(previousSteps=steps).toJson()).jsonObject
            return JsonObject(json+mapOf(BrowserAuthContinuation.PC_LOGIN_ORIGIN_KEY to JsonPrimitive(origin))+
                observed?.let {mapOf(BrowserAuthContinuation.PC_LOGIN_TASK_PAGE_KEY to JsonPrimitive(it))}.orEmpty()).toString()
        }
        assertEquals(target,BrowserAuthContinuation.pcTaskPage(context(listOf(open,read))))
        assertEquals(target,BrowserAuthContinuation.pcTaskPage(context(listOf(read),page)))
        assertNull(BrowserAuthContinuation.pcTaskPage(context(listOf(read),"https://courses.example.org.other/course/details")))
        val action=HarnessStep("act_on_pc_browser_page",buildJsonObject {
            put("action","back");put("snapshotId","fixture-snapshot")
        },StepEvidence("act_on_pc_browser_page",VerificationState.VERIFIED,""))
        assertNull(BrowserAuthContinuation.pcTaskPage(context(listOf(open,action,read))))
        assertNull(BrowserAuthContinuation.pcTaskPage(context(listOf(read))))
    }

    @Test fun aDismissedOrReplacedHandoffCannotBeParkedAsWaiting() {
        assertFalse(BrowserAuthContinuation.matchesHandoff(null,"original",confirmedInCurrentWork=false))
        assertTrue(BrowserAuthContinuation.matchesHandoff(null,"original",confirmedInCurrentWork=true))
        assertTrue(BrowserAuthContinuation.matchesHandoff("original","original",confirmedInCurrentWork=false))
        assertFalse(BrowserAuthContinuation.matchesHandoff("replacement","original",confirmedInCurrentWork=true))
    }

    @Test fun cancellationUsesTheLatestCheckpointButRejectsChangedScopeOrFinishedRuns() {
        val before=com.user.localagent.data.ChatRunRecord("run","thread","branch",projectId="project",
            projectRevision=2,status="running")
        val checkpoint=before.copy(contextJson="{\"progress\":true}",updatedAt=before.updatedAt+1)
        assertTrue(BrowserAuthContinuation.canCancel(before,checkpoint))
        assertTrue(BrowserAuthContinuation.canCancel(before,checkpoint.copy(status="paused",errorCode="waiting_browser_auth")))
        assertFalse(BrowserAuthContinuation.canCancel(before,checkpoint.copy(projectRevision=3)))
        assertFalse(BrowserAuthContinuation.canCancel(before,checkpoint.copy(branchId="new-branch")))
        assertFalse(BrowserAuthContinuation.canCancel(before,checkpoint.copy(status="completed")))
    }

    @Test fun reopenUsesTheOriginalOfficialPcSiteAndOnlySettledReads() {
        fun open(url:String)=HarnessStep("open_pc_browser_page",buildJsonObject {put("url",url)},
            StepEvidence("open_pc_browser_page",VerificationState.VERIFIED,"Observed"))
        val read=step("read_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        val steps=listOf(open("https://www.kairb.org/cme/cme_complete.php"),read)
        assertTrue(BrowserAuthContinuation.canReopenPcLogin(steps))
        val saved=QueuedChatRequest("run","thread","branch",null,"owner query","auto",false,emptyList(),"user",previousSteps=steps)
        assertTrue(BrowserAuthContinuation.canReopenLogin(saved.toJson()))
        assertFalse(BrowserAuthContinuation.canReopenLogin(saved.copy(previousSteps=listOf(read)).toJson()))
        assertTrue(BrowserAuthContinuation.canReopenPcLogin(listOf(open("https://kairb.org/"),read)))
        assertFalse(BrowserAuthContinuation.canReopenPcLogin(listOf(read)))
        assertFalse(BrowserAuthContinuation.canReopenPcLogin(listOf(open("https://www.kairb.org.example.org/"),read)))
        assertFalse(BrowserAuthContinuation.canReopenPcLogin(listOf(open("https://www.kairb.org:8443/"),read)))
        assertFalse(BrowserAuthContinuation.canReopenPcLogin(listOf(open("https://www.kairb.org/"),
            step("act_on_pc_browser_page",VerificationState.VERIFIED),read)))
    }

    @Test fun onlyAnActualOwnerCardCanContinueAPairedOpen() {
        val card=step("open_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PHONE_AUTH_REQUIRED)
        assertTrue(BrowserAuthContinuation.safeSteps(listOf(card)))
        assertFalse(BrowserAuthContinuation.safeSteps(listOf(step("open_pc_browser_page",VerificationState.FAILED,true,BrowserAgentTools.PC_AUTH_REQUIRED))))
        assertFalse(BrowserAuthContinuation.safeSteps(listOf(step("act_on_pc_browser_page",VerificationState.VERIFIED),card)))
    }
}
