package com.user.localagent

import kotlinx.serialization.json.*

/**
 * Facts the host shows about a run. The host never writes conversation sentences: model text is the
 * only prose in the chat, and these short labels are rendered as a status card by the UI.
 * [reason] and [instruction] are a few plain words; [instruction] keeps exact menu names when the
 * owner must find a phone setting.
 */
internal data class RunNotice(val reason:String,val action:String?=null,val instruction:String?=null) {
    init {
        require(reason.isNotBlank()&&reason.length<=120&&reason.none(Char::isISOControl))
        require(action==null||action in RunStatusLabels.actions)
        require(instruction==null||instruction.isNotBlank()&&instruction.length<=240&&instruction.none(Char::isISOControl))
    }
    fun json()=buildJsonObject {
        put("reason",reason)
        action?.let {put("action",it)}
        instruction?.let {put("instruction",it)}
    }
}

/** Structured status for one run, sent to the web UI as `runStatus` on the run's assistant message. */
internal data class RunStatusCard(val phase:String,val label:String,val reason:String?=null,
    val action:String?=null,val actionLabel:String?=null,val instruction:String?=null) {
    fun json()=buildJsonObject {
        put("phase",phase);put("label",label)
        reason?.let {put("reason",it)}
        action?.let {put("action",it)}
        actionLabel?.let {put("actionLabel",it)}
        instruction?.let {put("instruction",it)}
    }
}

internal object RunStatusLabels {
    const val KEY="hostRunNoticeV1"
    const val PRIVATE_RECALL_MODEL_UNAVAILABLE="private_recall_model_unavailable"
    const val PRIVATE_RECALL_ANSWER_UNAVAILABLE="private_recall_answer_unavailable"

    /** Action ids the UI maps to its existing buttons; the label is the plain button text. */
    val actions=mapOf(
        "open_screen_setup" to "설정 열기",
        "open_login" to "로그인하기",
        "reply" to "답하기",
        "open_pc_connection" to "PC 연결 보기",
        "open_calendar_permission" to "일정 허락하기",
        "new_request" to "다시 부탁하기",
        "choose_model" to "모델 고르기",
    )

    val privateRecallModelUnavailable=RunNotice("답할 모델 준비 필요","choose_model")
    val privateRecallAnswerUnavailable=RunNotice("기억 답변을 만들지 못함")

    /** Plain labels per phase id. */
    val phases=linkedMapOf(
        "queued" to "기다리는 중",
        "running" to "하는 중",
        "waiting_approval" to "허락 기다리는 중",
        "waiting_reply" to "답 기다리는 중",
        "waiting_login" to "로그인 기다리는 중",
        "waiting_time" to "다시 볼 때까지 기다리는 중",
        "incomplete" to "작업 미완료",
        "waiting_text_resume" to "답변 이어쓰기 가능",
        "handed_off" to "다음 실행으로 이어감",
        "status_unknown" to "상태 확인 필요",
        "failed" to "끝내지 못함",
        "interrupted" to "중간에 끊김",
        "cancelled" to "그만둠",
        "completed" to "끝남",
    )

    private val replyCodes=setOf(com.user.localagent.core.NextActionQuestion.PAUSE_CODE,
        com.user.localagent.core.NextActionQuestion.CLOUD_PAUSE_CODE,GOAL_OWNER_INPUT,FORM_OWNER_INPUT)
    private val failedPauses=setOf("tool_call_truncated","reasoning_budget_exhausted","wait_deadline","wait_auth_expired")

    /** Reason labels for runs saved before the host stored a [RunNotice]. Unknown codes show the phase only. */
    private val legacyReasons=mapOf(
        "screen_setup_system" to RunNotice("화면 연결 설정 필요","open_screen_setup"),
        "screen_setup_app" to RunNotice("화면 연결 설정 필요","open_screen_setup"),
        "screen_setup_reconnect" to RunNotice("화면 연결 다시 켜기 필요","open_screen_setup"),
        com.user.localagent.tools.PhoneCalendarReadEvidence.PAUSE_CODE to RunNotice("일정 보기 허락 필요","open_calendar_permission"),
        com.user.localagent.core.WebsiteExecutionPolicy.RECONNECT_CODE to RunNotice("PC 연결 기다리는 중","open_pc_connection"),
        "waiting_browser_auth" to RunNotice("사이트 로그인 필요","open_login"),
        "browser_auth_on_phone" to RunNotice("사이트 로그인 필요","open_login"),
        "browser_auth_resume_expired" to RunNotice("로그인 확인 시간 지남","open_login"),
        "browser_auth_resume_unavailable" to RunNotice("로그인 뒤 못 이어감"),
        "goal_recovery_scope_changed" to RunNotice("이전에 받은 권한 변경"),
        "goal_wait_scope_changed" to RunNotice("대기 중 작업 권한 변경"),
        "goal_wait_checkpoint_unavailable" to RunNotice("이전 작업 기록 확인 필요"),
        "execution_not_verified" to RunNotice("맡은 일의 결과를 확인하지 못함"),
        PRIVATE_RECALL_MODEL_UNAVAILABLE to privateRecallModelUnavailable,
        PRIVATE_RECALL_ANSWER_UNAVAILABLE to privateRecallAnswerUnavailable,
        "wait_deadline" to RunNotice("작업 마감 시간 지남"),
        "wait_auth_expired" to RunNotice("로그인 확인 시간 지남"),
        "wait_cancelled" to RunNotice("요청하신 대기 취소"),
    )

    fun waitingForGoal(status:String,errorCode:String?,context:JsonObject):Boolean =
        status=="paused"&&errorCode=="waiting_goal_condition"&&
            ("hostGoalWake" !in context || "hostGoalRetryAt" in context || context["hostGoalForegroundRetry"]==JsonPrimitive(true))

    fun phaseId(status:String,errorCode:String?,context:JsonObject=JsonObject(emptyMap())):String = when {
        status!="paused"->status.takeIf {it in phases}?:"status_unknown"
        errorCode in replyCodes->"waiting_reply"
        errorCode=="waiting_browser_auth"->"waiting_login"
        waitingForGoal(status,errorCode,context)->"waiting_time"
        errorCode=="browser_auth_resumed"->"handed_off"
        errorCode=="form_answer_received"->"handed_off"
        errorCode=="wait_cancelled"->"cancelled"
        errorCode in failedPauses->"failed"
        else->"incomplete"
    }

    fun read(context:JsonObject):RunNotice? {
        val value=context[KEY] as? JsonObject?:return null
        fun text(key:String)=(value[key] as? JsonPrimitive)?.takeIf {it.isString}?.content
        return runCatching {RunNotice(checkNotNull(text("reason")),text("action"),text("instruction"))}.getOrNull()
    }

    fun write(context:JsonObject,notice:RunNotice):JsonObject = JsonObject(context+(KEY to notice.json()))

    fun unavailableQuestion(question:String,canResume:Boolean):RunNotice? = when {
        question.isBlank()->RunNotice("이어갈 질문을 받지 못함")
        !canResume->RunNotice("이전 작업 상태를 확인할 수 없어 답을 받아 이어가기 어려움",instruction="마지막 작업 결과부터 확인")
        else->null
    }

    /** Keep report endings with facts the status card does not show, such as the next check time. */
    fun repeatsVisibleCard(card:JsonObject?,ending:String,hasMessageText:Boolean):Boolean {
        if(card==null)return false
        val phase=(card["phase"] as? JsonPrimitive)?.contentOrNull ?: return false
        if(phase in setOf("queued","running","waiting_approval") || phase=="completed"&&hasMessageText)return false
        val label=(card["label"] as? JsonPrimitive)?.contentOrNull ?: return false
        val reason=(card["reason"] as? JsonPrimitive)?.contentOrNull
        return ending==label || reason!=null && ending=="$label · $reason"
    }

    fun card(status:String,errorCode:String?,context:JsonObject,canOpenLogin:Boolean=false,
        hasGoalSuccessor:Boolean=false,canContinueAnswer:Boolean=false):RunStatusCard {
        val fileMismatch=GoalAutopilotPauseReason.FILE_READBACK_MISMATCH
        val phase=when {
            errorCode==fileMismatch.code->"interrupted"
            status in setOf("paused","completed")&&hasGoalSuccessor->"handed_off"
            status=="paused"&&canOpenLogin&&errorCode in BrowserAuthContinuation.reopenablePauses->"waiting_login"
            status in setOf("paused","interrupted","failed","cancelled")&&canContinueAnswer&&
                phaseId(status,errorCode,context) in setOf("incomplete","interrupted","failed","cancelled")->"waiting_text_resume"
            else->phaseId(status,errorCode,context)
        }
        // Older cloud runs saved a reply button even when their checkpoint could not accept an answer.
        val notice=if(errorCode==fileMismatch.code)RunNotice(fileMismatch.label,instruction="어떤 파일 내용을 남길지 확인")
        else read(context)?.takeUnless { it.action=="reply" && phase!="waiting_reply" } ?:legacyReasons[errorCode]
            ?:GoalAutopilotPauseReason.entries.find {it.code==errorCode}?.let {RunNotice(it.label)}
        val action=when {
            phase=="handed_off"||phase=="waiting_text_resume"->null
            notice?.action=="open_login"&&!canOpenLogin->null
            else->notice?.action?:if(phase=="waiting_reply")"reply" else null
        }
        return RunStatusCard(phase,phases.getValue(phase),notice?.reason,action,action?.let(actions::get),notice?.instruction)
    }
}

/**
 * Deterministic output check for model-written status text. Intent is never classified here: the text
 * is only rejected when a sentence claims a finished or applied result that the run state does not show.
 */
internal object ModelStatusText {
    private val claim=Regex("완료|끝냈|끝났|마쳤|성공|저장했|저장해 ?(뒀|두었|놨|놓았)|보냈|발송했|전송했|등록했|예약했|신청했|결제했|주문했|" +
        "바꿨|바꾸었|변경했|적용했|처리했|삭제했|지웠|만들었|체크인했|출석했|해 ?(뒀|두었|놨|놓았)어|됐어요|되었어요|되었습니다|했습니다|done|completed|success",
        RegexOption.IGNORE_CASE)
    private val negation=Regex("못|않|안 |안했|아직|실패|모르|확인 ?(이 )?필요|확인하지|없어|없었|불확실|미확인|멈췄|중단")

    fun acceptable(text:String?,completed:Boolean):Boolean {
        val body=text?.trim().orEmpty()
        if(body.isBlank()||body.length>4000)return false
        if(completed)return true
        return body.split(Regex("[.!?。\n]+")).none {sentence->claim.containsMatchIn(sentence)&&!negation.containsMatchIn(sentence)}
    }

    /** Model text to post for a run that ends with [completed]; null means the status card alone is shown. */
    fun choose(modelText:String?,completed:Boolean):String? = modelText?.trim()?.takeIf {acceptable(it,completed)}
}
