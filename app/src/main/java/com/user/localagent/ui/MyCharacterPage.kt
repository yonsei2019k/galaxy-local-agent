package com.user.localagent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.user.localagent.runtime.R
import kotlinx.coroutines.CancellationException

/** What the 나의 <이름> rows open. Every row reuses an existing destination; nothing new is stored. */
internal class MyCharacterActions(
    val changeCharacter: () -> Unit,
    val openArchive: () -> Unit,
    val openQueue: () -> Unit,
    val openGoal: () -> Unit,
    val openAssistant: () -> Unit,
    val openSettings: () -> Unit,
)

/** Row titles of 나의 <이름>, in order (kept in one place for the JVM test). */
internal object MyCharacterRows {
    const val DONE = "한 일 보기"
    const val QUEUE = "대기 중인 요청"
    const val GOAL = "대화의 목표"
    const val SAVED = "저장한 대화"
    const val ASSISTANT = "설정 도우미에게 묻기"
    const val SETTINGS = "설정"
    val groups = listOf("한 일" to listOf(DONE), "예약한 일" to listOf(QUEUE, GOAL), "사용량" to listOf(SAVED),
        "" to listOf(ASSISTANT, SETTINGS))
}

/** "12개" for a known count, "확인 중" until it is read. */
internal fun countLabel(count: Long?): String = count?.let { "${it}개" } ?: "확인 중"

/**
 * 나의 <이름> (design 2.0): the 200 character, its name, a "모습·이름 바꾸기" pill, then grouped rows for 한 일,
 * 예약한 일 and 사용량. Counts are read from the existing stores ([savedCount], [queuedCount]); each row opens the
 * screen or sheet that already does the job (보관함, the waiting requests, the goal editor, the settings helper).
 */
@Composable
internal fun MyCharacterPage(
    character: CharacterPreference,
    actions: MyCharacterActions,
    savedCount: suspend () -> Long,
    queuedCount: Int,
    modifier: Modifier = Modifier,
) {
    var saved by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        saved = try { savedCount() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
    }
    LazyColumn(modifier.fillMaxWidth().testTag("my-character-page"),
        verticalArrangement = Arrangement.spacedBy(ZipListRowStyle.GroupGap), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(ZipHapTokens.Space3)) {
                SettingsPortrait(character, 200.dp)
                Text("나의 ${character.name}", Modifier.semantics { heading() }, style = ZipType.Display, color = ZipHapTokens.TextStrong)
                ZipPill(AssistantShortcut.CHANGE_CHARACTER.label, actions.changeCharacter, Modifier.testTag("assistant-change-character"),
                    ZipPillKind.Secondary, ZipPillSize.Small)
            }
        }
        item {
            ZipListGroup(label = "한 일") {
                ZipListRow(MyCharacterRows.DONE, clay = R.drawable.zi_clay_tasks, secondary = "보관함에서 끝낸 일과 대화를 봐요.",
                    onClick = actions.openArchive)
            }
        }
        item {
            ZipListGroup(label = "예약한 일") {
                ZipListRow(MyCharacterRows.QUEUE, clay = R.drawable.zi_clay_running, onClick = actions.openQueue,
                    trailing = ZipListRowTrailing.Value("${queuedCount}개"))
                ZipListRow(MyCharacterRows.GOAL, clay = R.drawable.zi_clay_calendar, secondary = "이 대화에서 이어 갈 목표를 정해요.",
                    onClick = actions.openGoal)
            }
        }
        item {
            ZipListGroup(label = "사용량") {
                ZipListRow(MyCharacterRows.SAVED, clay = R.drawable.zi_clay_archive, trailing = ZipListRowTrailing.Value(countLabel(saved)))
            }
        }
        item {
            ZipListGroup {
                ZipListRow(MyCharacterRows.ASSISTANT, clay = R.drawable.zi_clay_chat, secondary = "업데이트, 음성, 연결 설정을 물어봐요.",
                    onClick = actions.openAssistant)
                ZipListRow(MyCharacterRows.SETTINGS, clay = R.drawable.zi_clay_settings, onClick = actions.openSettings)
            }
        }
    }
}
