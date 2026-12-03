package com.user.localagent

import com.user.localagent.core.ToolRegistry
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RunStatusNoticeTest {
    private val technical=Regex("_|\\b(read_screen|screen_action|UNKNOWN_EFFECT|null|true|false)\\b|[a-z]+[A-Z]")

    @Test fun interruptedFileConflictShowsTheCurrentReasonInsteadOfAnOldAction(){
        val stale=RunStatusLabels.write(buildJsonObject {},RunNotice("이전 로그인 확인","open_login"))
        val card=RunStatusLabels.card("interrupted",GoalAutopilotPauseReason.FILE_READBACK_MISMATCH.code,
            stale,canOpenLogin=true,canContinueAnswer=true)
        assertEquals("interrupted",card.phase)
        assertEquals("파일 내용이 저장하려던 내용과 다름",card.reason)
        assertEquals("어떤 파일 내용을 남길지 확인",card.instruction)
        assertNull(card.action)
    }

    @Test fun everyRegisteredToolHasAPlainReportLabel(){
        val missing=ToolRegistry.definitions.keys.filter {ToolReportLabels.label(it)==ToolReportLabels.UNKNOWN}
        assertTrue("도구 이름표 없음: $missing",missing.isEmpty())
        ToolRegistry.definitions.keys.forEach {name->
            val label=ToolReportLabels.label(name)
            assertNotEquals(name,label)
            assertFalse("$name -> $label",technical.containsMatchIn(label))
        }
        assertEquals("작업 단계",ToolReportLabels.label("made_up_tool"))
    }

    @Test fun statusLabelsReasonsAndButtonsAreShortPlainWords(){
        val labels=RunStatusLabels.phases.values+RunStatusLabels.actions.values+GoalAutopilotPauseReason.entries.map {it.label}
        labels.forEach {
            assertFalse(it,technical.containsMatchIn(it))
            assertTrue(it,it.length<=30)
        }
    }

    @Test fun cardCarriesStructuredStatusInsteadOfASentence(){
        val notice=RunNotice("화면 연결 설정 필요","open_screen_setup","휴대폰 설정 → 접근성 → 설치된 앱")
        val context=RunStatusLabels.write(JsonObject(emptyMap()),notice)
        val card=RunStatusLabels.card("paused","screen_setup_system",context)
        assertEquals("incomplete",card.phase)
        assertEquals("작업 미완료",card.label)
        assertEquals(notice.reason,card.reason)
        assertEquals("설정 열기",card.actionLabel)
        assertEquals(notice.instruction,card.instruction)
        val json=card.json()
        assertEquals(setOf("phase","label","reason","action","actionLabel","instruction"),json.keys)

        val failed=RunStatusLabels.card("failed","IllegalStateException",JsonObject(emptyMap()))
        assertEquals("failed",failed.phase);assertEquals("끝내지 못함",failed.label);assertNull(failed.reason)
        assertEquals("completed",RunStatusLabels.card("completed",null,JsonObject(emptyMap())).phase)
        val reply=RunStatusLabels.card("paused",GOAL_OWNER_INPUT,JsonObject(emptyMap()))
        assertEquals("waiting_reply",reply.phase);assertEquals("reply",reply.action)
        val goal=RunStatusLabels.card("paused",GoalAutopilotPauseReason.TOOL_BUDGET.code,JsonObject(emptyMap()))
        assertEquals(GoalAutopilotPauseReason.TOOL_BUDGET.label,goal.reason)
    }

    @Test fun quietRecallDistinguishesMissingModelFromMissingAnswer(){
        val empty=JsonObject(emptyMap())
        val missingModel=RunStatusLabels.card("paused",RunStatusLabels.PRIVATE_RECALL_MODEL_UNAVAILABLE,empty)
        val missingAnswer=RunStatusLabels.card("paused",RunStatusLabels.PRIVATE_RECALL_ANSWER_UNAVAILABLE,empty)
        assertEquals("모델 고르기",missingModel.actionLabel)
        assertNull(missingAnswer.action)
        assertNotEquals(missingModel.reason,missingAnswer.reason)
        assertEquals("incomplete",missingModel.phase)
        assertEquals("incomplete",missingAnswer.phase)
    }

    @Test fun endedRunsDoNotAppearToBeWaitingForAnAction(){
        val empty=JsonObject(emptyMap())
        val lookup=RunStatusLabels.card("paused","execution_not_verified",empty)
        assertEquals("incomplete",lookup.phase)
        assertEquals("맡은 일의 결과를 확인하지 못함",lookup.reason)
        assertNull(lookup.action)
        assertEquals("incomplete",RunStatusLabels.card("paused","partial_verified_browser_reads",empty).phase)
        assertEquals("failed",RunStatusLabels.card("paused","tool_call_truncated",empty).phase)
        assertEquals("incomplete",RunStatusLabels.card("paused","browser_auth_resume_expired",empty).phase)
        assertEquals("waiting_login",RunStatusLabels.card("paused","waiting_browser_auth",empty).phase)
        assertEquals("handed_off",RunStatusLabels.card("paused","browser_auth_resumed",empty).phase)
        assertEquals("waiting_time",RunStatusLabels.card("paused","waiting_goal_condition",
            buildJsonObject {put("hostGoalWaitKind","time")}).phase)
        assertEquals("incomplete",RunStatusLabels.card("paused","waiting_goal_condition",
            buildJsonObject {put("hostGoalWake",JsonObject(emptyMap()))}).phase)
    }

    @Test fun oldReplyNoticesOnlyShowAQuestionActionOnAResumableRun(){
        val old=RunStatusLabels.write(JsonObject(emptyMap()),RunNotice("답 기다리는 중","reply"))
        val ended=RunStatusLabels.card("paused","execution_not_verified",old)
        assertEquals("incomplete",ended.phase)
        assertEquals("맡은 일의 결과를 확인하지 못함",ended.reason)
        assertNull(ended.action)
        val waiting=RunStatusLabels.card("paused",com.user.localagent.core.NextActionQuestion.CLOUD_PAUSE_CODE,old)
        assertEquals("waiting_reply",waiting.phase)
        assertEquals("reply",waiting.action)
    }

    @Test fun onlyAnAnswerableNonemptyQuestionEntersTheReplyFlow(){
        val question="어느 날짜로 볼까요?"
        assertNull(RunStatusLabels.unavailableQuestion(question,true))
        val missing=RunStatusLabels.unavailableQuestion("  ",true)
        assertEquals("이어갈 질문을 받지 못함",missing?.reason)
        assertNull(missing?.action)
        val unsafe=RunStatusLabels.unavailableQuestion(question,false)
        assertEquals("마지막 작업 결과부터 확인",unsafe?.instruction)
        assertNull(unsafe?.action)
    }

    @Test fun onlyDropTheEndingAlreadyVisibleBesideTheAssistantMessage(){
        val partial=RunStatusCard("incomplete","작업 미완료","메모 읽기 결과를 받지 못함").json()
        assertTrue(RunStatusLabels.repeatsVisibleCard(partial,"작업 미완료 · 메모 읽기 결과를 받지 못함",true))
        val next=RunStatusCard("waiting_time","다시 볼 때까지 기다리는 중").json()
        assertFalse(RunStatusLabels.repeatsVisibleCard(next,"12월 1일 15:00 이후 다시 확인",true))
        val done=RunStatusCard("completed","끝남").json()
        assertFalse(RunStatusLabels.repeatsVisibleCard(done,"끝남",true))
        assertTrue(RunStatusLabels.repeatsVisibleCard(done,"끝남",false))
        assertFalse(RunStatusLabels.repeatsVisibleCard(done,"목표 기준 모두 확인함",false))
        assertFalse(RunStatusLabels.repeatsVisibleCard(RunStatusCard("running","하는 중").json(),"하는 중",false))
    }

    @Test fun resumableLoginAndTextUseTheirActualAffordances(){
        val empty=JsonObject(emptyMap())
        val oldLogin=RunStatusLabels.card("paused","browser_auth_on_phone",empty)
        assertEquals("incomplete",oldLogin.phase)
        assertNull(oldLogin.action)
        val reopen=RunStatusLabels.card("paused","browser_auth_on_phone",empty,canOpenLogin=true)
        assertEquals("waiting_login",reopen.phase)
        assertEquals("open_login",reopen.action)
        val text=RunStatusLabels.card("paused",null,empty,canContinueAnswer=true)
        assertEquals("waiting_text_resume",text.phase)
        val goalReply=RunStatusLabels.card("paused",GOAL_OWNER_INPUT,empty,canContinueAnswer=true)
        assertEquals("waiting_reply",goalReply.phase)
    }

    @Test fun noCannedSentenceIsChosenWithoutModelText(){
        // Pause, failure and completion without model text post nothing to the chat; the card carries the facts.
        assertNull(ModelStatusText.choose(null,completed=false))
        assertNull(ModelStatusText.choose("  ",completed=false))
        assertNull(ModelStatusText.choose(null,completed=true))
    }

    @Test fun modelTextIsPreferredWhenItExists(){
        val text="출석 버튼을 눌렀는데 화면이 그대로라 아직 출석이 됐는지는 몰라요. 화면을 한 번 더 볼게요."
        assertEquals(text,ModelStatusText.choose(text,completed=false))
        assertEquals("오늘 출석을 마쳤어요.",ModelStatusText.choose("오늘 출석을 마쳤어요.",completed=true))
    }

    @Test fun modelPhraseThatFalselyClaimsSuccessIsRejected(){
        listOf("오늘 출석체크를 완료했어요.","메모를 저장해 뒀어요!","메일을 보냈어요.","예약했어요. 확인해 보세요.",
            "출석이 됐어요.","All done").forEach {
            assertFalse(it,ModelStatusText.acceptable(it,completed=false))
            assertNull(ModelStatusText.choose(it,completed=false))
        }
        listOf("메일은 아직 보내지 못했어요.","저장했는지 확인이 필요해요.","로그인 화면에서 멈췄어요.").forEach {
            assertTrue(it,ModelStatusText.acceptable(it,completed=false))
        }
    }
}
