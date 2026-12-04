package com.user.localagent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Design 2.0 phase 3 native screens (보관함, 할 수 있는 일, 나의 <이름>, 설정). Compose rendering needs a device, so
 * these JVM tests pin the data each screen draws: kinds and clay icons, the moved quick jobs, the row structure and
 * the source rule (no icon tiles, no expanding settings cards). Photos on a phone are still required.
 */
class DesignPhase3ScreensTest {
    private val a = "00000000-0000-0000-0000-000000000001"

    @Test fun archiveKindComesOnlyFromTheSavedMarkers() {
        assertEquals(ArchiveKind.PDF, archiveItem("보고서예요\n[[file:artifact-$a.pdf]]").kind)
        assertEquals(ArchiveKind.TABLE, archiveItem("[[file:artifact-$a.xlsx]]").kind)
        assertEquals(ArchiveKind.FILE, archiveItem("[[file:artifact-$a.docx]]").kind)
        assertEquals(ArchiveKind.PHOTO, archiveItem("[[image:image-$a.png]]").kind)
        // Wording alone never makes a file or photo row.
        assertEquals(ArchiveKind.CHAT, archiveItem("PDF 파일 사진 만들어 줘").kind)
        assertEquals("보고서예요", archiveItem("보고서예요\n[[file:artifact-$a.pdf]]").title)
        assertEquals("artifact-$a.pdf", archiveItem("[[file:artifact-$a.pdf]]").title)
        assertEquals("이미지 1개", archiveItem("[[image:image-$a.png]]").title)
        assertEquals("2026.12.05 10:00 · 나", archiveSecondary("2026.12.05 10:00", true, "모모"))
        assertEquals("2026.12.05 10:00 · 모모", archiveSecondary("2026.12.05 10:00", false, "모모"))
    }

    @Test fun archiveSegmentsCoverEveryKindAndEachKindHasItsOwnClay() {
        assertEquals(listOf("전체", "파일", "사진", "대화"), ArchiveSegment.entries.map { it.label })
        assertEquals(ArchiveKind.entries.toSet(), ArchiveSegment.ALL.kinds)
        assertEquals(ArchiveKind.entries.toSet(), ArchiveSegment.entries.drop(1).flatMap { it.kinds }.toSet())
        assertEquals(ArchiveKind.entries.size, ArchiveKind.entries.map { it.clay }.toSet().size)
    }

    @Test fun quickJobsMovedFromTheDrawerKeepTheWebRequests() {
        assertEquals(listOf("안 쓴 구매후기 챙기기", "오늘 출석 체크 챙기기", "안 쓰는 사이트 탈퇴 정리"), quickJobs.map { it.title })
        val web = listOf(File("../web-ui/src/QuickJobs.tsx"), File("web-ui/src/QuickJobs.tsx")).first { it.isFile }.readText()
        quickJobs.forEach { job ->
            assertTrue(job.title, web.contains("label: '${job.title}'"))
            assertTrue(job.title, web.contains("request: '${job.request}'"))
        }
        assertEquals(3, quickJobs.map { it.clay }.toSet().size)
    }

    @Test fun myCharacterPageHasDoneScheduledAndUsageGroups() {
        assertEquals(listOf("한 일", "예약한 일", "사용량", ""), MyCharacterRows.groups.map { it.first })
        assertTrue(MyCharacterRows.groups.flatMap { it.second }.containsAll(listOf("대기 중인 요청", "대화의 목표", "설정")))
        assertEquals("확인 중", countLabel(null))
        assertEquals("12개", countLabel(12))
    }

    @Test fun nativeSourcesUseOnlyTheSharedComponents() {
        fun source(path: String) = listOf(File("src/main/java/com/user/localagent/$path"), File("app/src/main/java/com/user/localagent/$path"))
            .first { it.isFile }.readText()
        val shelf = source("ui/OfficeCapabilityShelf.kt")
        assertFalse("chip toggle is gone", shelf.contains("ZipFilterChip"))
        assertTrue(shelf.contains("ZipLargeTitle(\"할 수 있는 일\")"))
        val archive = source("ui/ConversationHistoryPanel.kt")
        assertTrue(archive.contains("ZipLargeTitle(\"보관함\")"))
        assertFalse(archive.contains("AlertDialog"))
        val settings = source("ui/SimpleSettings.kt")
        assertTrue("disclosures open a sheet", settings.contains("ZipSheet("))
        assertFalse(settings.contains("expanded"))
        val main = source("MainActivity.kt")
        assertFalse(main.contains("수동 설정"))
        listOf("ZipIconTile", "ZipTone", "ZipMenuRow", "ZipMenuIcon", "ZipFeatureHeader").forEach { legacy ->
            listOf("ui/ZipComponents.kt", "ui/ZipMaterial.kt", "MainActivity.kt").forEach { file ->
                assertFalse("$legacy in $file", Regex("\b$legacy\b").containsMatchIn(source(file)))
            }
        }
    }
}
