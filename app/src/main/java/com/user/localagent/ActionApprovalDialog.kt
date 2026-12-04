package com.user.localagent

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalView
import com.user.localagent.core.CapabilityPolicy
import com.user.localagent.ui.ZipPill
import com.user.localagent.ui.ZipPillKind
import com.user.localagent.ui.ZipType
import com.user.localagent.ui.ZipHapTokens
import com.user.localagent.ui.ZipMetalLockTile

internal fun approvalTitle(action:PendingAction):String =
    if(action.recipientChoices.isNotEmpty())"문자를 받을 사람 선택" else when(action.call.name){
        com.user.localagent.core.KakaoShare.TOOL->"카카오톡에 공유할 내용 확인"
        "prepare_sms"->"문자 초안 확인"
        "prepare_email"->"메일 초안 확인"
        "send_gmail_message","reply_gmail_message"->"보낼 메일 확인"
        "reply_messenger_notification"->"보낼 답장 확인"
        "prepare_calendar_event","create_google_calendar_event"->"일정 확인"
        "create_reminder","update_reminder","delete_reminder"->"알림 확인"
        "create_alarm"->"알람 확인"
        "save_note","update_note","patch_note","delete_note"->"메모 변경 확인"
        "save_memory","delete_memory"->"기억 변경 확인"
        "write_project_file"->"파일 변경 확인"
        else->"작업 내용 확인"
    }

@Composable
private fun ApprovalContents(action:PendingAction,review:String,modifier:Modifier) {
    val remember by action.remember.collectAsState()
    val recipient by action.selectedRecipient.collectAsState()
    Column(modifier.verticalScroll(rememberScrollState())) {
        Text(review,style=ZipType.Small)
        action.recipientChoices.forEach { candidate->
            Row(verticalAlignment=Alignment.CenterVertically) {
                RadioButton(recipient==candidate.phoneNumber,onClick={action.selectedRecipient.value=candidate.phoneNumber},
                    colors=RadioButtonDefaults.colors(selectedColor=ZipHapTokens.NightText,unselectedColor=ZipHapTokens.NightMuted))
                Text(candidate.name+"\n"+candidate.phoneNumber,style=ZipType.Body)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("확인한 이 작업만 진행해요.",style=ZipType.Small)
        if(action.recipientChoices.isEmpty()&&CapabilityPolicy.canPreapprove(action.call.name)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Checkbox(remember,onCheckedChange={action.remember.value=it},
                    colors=CheckboxDefaults.colors(checkedColor=ZipHapTokens.NightText,
                        checkmarkColor=ZipHapTokens.Night,uncheckedColor=ZipHapTokens.NightMuted))
                Text("같은 범위의 반복 생성·수정을 허용",style=ZipType.Small)
            }
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
private fun ApprovalConfirm(action:PendingAction,onDecision:(Boolean)->Unit,modifier:Modifier=Modifier) {
    val recipient by action.selectedRecipient.collectAsState()
    val view = LocalView.current
    ZipPill(
        if(action.recipientChoices.isEmpty())"확인하고 실행" else "선택한 번호로 초안 준비",
        onClick={
            val pending = !action.decision.isCompleted
            onDecision(true)
            val accepted = pending && action.decision.isCompleted &&
                !action.decision.isCancelled && action.decision.getCompleted()
            if (accepted && view.hasWindowFocus()) {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            }
        },
        modifier=modifier,
        kind=ZipPillKind.Primary,
        onDark=true,
        enabled=!action.decision.isCompleted&&(action.recipientChoices.isEmpty()||recipient!=null),
    )
}

@Composable
internal fun ActionApprovalDialog(
    action:PendingAction,review:String,onDecision:(Boolean)->Unit={action.decision.complete(it)}
) {
    AlertDialog(
        onDismissRequest={onDecision(false)},
        icon={ZipMetalLockTile(size=44.dp)},
        title={Text(approvalTitle(action),style=ZipType.Title)},
        text={ApprovalContents(action,review,Modifier.heightIn(max=460.dp))},
        confirmButton={ApprovalConfirm(action,onDecision)},
        dismissButton={ZipPill("취소",{onDecision(false)},kind=ZipPillKind.Secondary,onDark=true)},
        containerColor=ZipHapTokens.Night,
        titleContentColor=ZipHapTokens.NightText,
        textContentColor=ZipHapTokens.NightText
    )
}

@Composable
internal fun InlineActionApproval(action:PendingAction,review:String,onDecision:(Boolean)->Unit) {
    Surface(
        modifier=Modifier.fillMaxSize(),
        shape=MaterialTheme.shapes.large,
        color=ZipHapTokens.Night,
        contentColor=ZipHapTokens.NightText,
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal=14.dp,vertical=8.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                ZipMetalLockTile(size=32.dp)
                Text(approvalTitle(action),style=ZipType.Title, maxLines=2)
            }
            Spacer(Modifier.height(6.dp))
            ApprovalContents(action,review,Modifier.weight(1f).fillMaxWidth())
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                ZipPill("취소",{onDecision(false)},kind=ZipPillKind.Secondary,onDark=true)
                ApprovalConfirm(action,onDecision)
            }
        }
    }
}
