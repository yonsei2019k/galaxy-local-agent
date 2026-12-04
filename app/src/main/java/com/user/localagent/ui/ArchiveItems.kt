package com.user.localagent.ui

import androidx.annotation.DrawableRes
import com.user.localagent.runtime.R

/**
 * 보관함 item kinds (design 2.0 plan section 4). Each kind has one clay icon at the leading edge of its row. The kind
 * is read only from what the saved message already carries (its private file and image markers), never guessed
 * from the wording, so a plain message stays a 대화 row.
 */
internal enum class ArchiveKind(val label: String, @DrawableRes val clay: Int) {
    FILE("파일", R.drawable.zi_clay_file),
    PDF("PDF", R.drawable.zi_clay_pdf),
    TABLE("표", R.drawable.zi_clay_sheet),
    PHOTO("사진", R.drawable.zi_clay_photo),
    CHAT("대화", R.drawable.zi_clay_conversation),
}

/** The segment pills of 보관함, in order. Each one keeps the kinds it shows. */
internal enum class ArchiveSegment(val label: String, val kinds: Set<ArchiveKind>) {
    ALL("전체", ArchiveKind.entries.toSet()),
    FILES("파일", setOf(ArchiveKind.FILE, ArchiveKind.PDF, ArchiveKind.TABLE)),
    PHOTOS("사진", setOf(ArchiveKind.PHOTO)),
    CHATS("대화", setOf(ArchiveKind.CHAT)),
}

internal data class ArchiveItem(val kind: ArchiveKind, val title: String)

private val marker = Regex("""\[\[(?:file|image):[^\]]*]]""")

/** Kind and row title of one saved message. */
internal fun archiveItem(text: String): ArchiveItem {
    val images = chatImageNames(text)
    val files = chatFileNames(text)
    val plain = text.replace(marker, " ").lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    val title = plain.take(80).ifEmpty { files.firstOrNull() ?: "" }
    return when {
        files.isNotEmpty() -> {
            val extension = files.first().substringAfterLast('.', "").lowercase()
            val kind = when (extension) {
                "pdf" -> ArchiveKind.PDF
                "xlsx", "csv" -> ArchiveKind.TABLE
                else -> ArchiveKind.FILE
            }
            ArchiveItem(kind, title.ifEmpty { files.first() })
        }
        images.isNotEmpty() -> ArchiveItem(ArchiveKind.PHOTO, title.ifEmpty { "이미지 ${images.size}개" })
        else -> ArchiveItem(ArchiveKind.CHAT, title.ifEmpty { "빈 메시지" })
    }
}

/** "날짜 · 출처" under the row title. */
internal fun archiveSecondary(date: String, fromOwner: Boolean, assistantName: String): String =
    "$date · ${if (fromOwner) "나" else assistantName}"
