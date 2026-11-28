package com.user.localagent.ui

import android.view.HapticFeedbackConstants
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunOutcomeFeedbackTest {
    private val verified = UiRunActivityEvent("verified", UiWorkEventKind.VERIFICATION, "검증",
        evidence = UiWorkEvidence.VERIFIED)
    private val completed = UiRunActivity("run", "room", "reply", "completed", events = listOf(verified))

    @Test
    fun historicalOrUnverifiedCompletionIsQuiet() {
        assertNull(workOutcomeHaptic(emptyMap(), listOf(completed)))
        assertNull(workOutcomeHaptic(mapOf("run" to "completed"), listOf(completed)))
        assertNull(workOutcomeHaptic(mapOf("run" to "running"), listOf(completed.copy(events = emptyList()))))
        val progress = buildJsonObject { put("done", 2); put("total", 3) }
        assertNull(workOutcomeHaptic(mapOf("run" to "running"), listOf(completed.copy(progress = progress))))
    }

    @Test
    fun reactsOnlyToNewVerifiedCompletionOrFailure() {
        assertEquals(HapticFeedbackConstants.CONFIRM,
            workOutcomeHaptic(mapOf("run" to "running"), listOf(completed)))
        assertEquals(HapticFeedbackConstants.REJECT,
            workOutcomeHaptic(mapOf("run" to "running"), listOf(completed.copy(status = "failed"))))
        assertNull(workOutcomeHaptic(mapOf("run" to "running"), listOf(completed.copy(status = "cancelled"))))
    }
}
