package com.user.localagent.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

internal enum class SettingsPage(val title: String) {
    HOME("설정"),
    AUTOMATION("자동으로 도와주기"),
    PRIVACY("개인정보와 권한"),
    UPDATES("앱 업데이트"),
}

/** A settings destination on its own: one [ZipListGroup] holding one [SettingsRow]. */
@Composable
internal fun SettingsEntry(
    title: String,
    description: String,
    @DrawableRes clay: Int? = null,
    onOpen: () -> Unit,
) {
    ZipListGroup { SettingsRow(title, description, clay, onOpen) }
}

/** One navigating row inside a settings [ZipListGroup]: clay icon, title, grey description and a chevron. */
@Composable
internal fun SettingsRow(
    title: String,
    description: String,
    @DrawableRes clay: Int? = null,
    onOpen: () -> Unit,
) {
    ZipListRow(title, clay = clay, secondary = description, onClick = onOpen)
}

/**
 * A settings item whose details open in a bottom sheet (design 2.0: no expanding cards; one screen, one task).
 * The row stays where the old expanding card was; the same content renders inside the [ZipSheet].
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsDisclosure(
    title: String,
    description: String,
    @DrawableRes clay: Int? = null,
    content: @Composable () -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsEntry(title, description, clay) { open = true }
    if (open) {
        ZipSheet(
            onDismissRequest = { open = false },
            modifier = Modifier.testTag("settings-sheet"),
            title = title,
            actions = { ZipSecondaryButton("닫기", { open = false }) },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(ZipHapTokens.Space2)) { content() }
        }
    }
}
