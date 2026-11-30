package com.user.localagent

import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.core.HarnessStep
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.StepEvidence
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScheduledReadEnvelopeTest {
    private val request = QueuedChatRequest(
        ScheduledReadPolicy.ID_PREFIX + "a".repeat(64), "room-a", "branch-a", "project-a",
        "Read the original request\nwithout changing it.", ConversationPrivacy.LOCAL_SELECTION,
        false, emptyList(), "message-a", scheduledReadTool = "search_notes",
    )

    @Test fun roundTripRetainsOriginalTextAndOneLocalRead() {
        assertEquals(request, QueuedChatRequest.fromJson(request.toJson()))
        assertNull(QueuedChatRequest.fromJson(request.copy(scheduledReadTool=null).toJson()).scheduledReadTool)
    }

    @Test fun clockRedeliveryRequiresSameOccurrenceAndAnActualVerifiedRead() {
        val tool=ScheduledReadPolicy.CLOCK_TOOL
        val original=request.copy(scheduledReadTool=tool,scheduledClockReceiptOnly=true)
        val call=ToolCall("clock-receipt",tool,buildJsonObject {})
        val value="2026-11-29T09:00:00+09:00[Asia/Seoul]"
        val result=ToolResult(call.id,true,value,VerificationState.VERIFIED,"fixture")
        val marker=checkNotNull(ScheduledClockObservation.capture(original,ObservedToolOutcome(call,result)))
        val saved=JsonObject(mapOf(ScheduledClockObservation.KEY to marker))
        val recorded=original.copy(previousSteps=listOf(HarnessStep(call,StepEvidence(tool,VerificationState.VERIFIED,"fixture"))))
        assertEquals(ObservedToolOutcome(call,result),ScheduledClockObservation.restore(recorded,saved))
        assertNull(ScheduledClockObservation.restore(original,saved))
        assertNull(ScheduledClockObservation.restore(recorded.copy(runId=ScheduledReadPolicy.ID_PREFIX+"b".repeat(64)),saved))
        assertNull(ScheduledClockObservation.capture(original,ObservedToolOutcome(call,result.copy(verification=VerificationState.UNVERIFIED))))
        assertNull(ScheduledClockObservation.capture(original,ObservedToolOutcome(call,result.copy(content="not a timestamp"))))
    }

    @Test fun fastClockMarkerSurvivesPromotionPayloadAndRejectsAnotherTool() {
        val clock = request.copy(scheduledReadTool = ScheduledReadPolicy.CLOCK_TOOL, scheduledClockReceiptOnly = true)
        assertEquals(clock, QueuedChatRequest.fromJson(clock.toJson()))
        assertFalse(QueuedChatRequest.fromJson(request.toJson()).scheduledClockReceiptOnly)
        assertThrows(IllegalArgumentException::class.java) { request.copy(scheduledClockReceiptOnly = true) }
        assertThrows(IllegalArgumentException::class.java) {
            clock.copy(threadId = officeRoomId, projectId = null, officeStage = OfficeStage.WORKFLOW)
        }
        val malformed = clock.toJson().replace("\"scheduledClockReceiptOnly\":true", "\"scheduledClockReceiptOnly\":\"true\"")
        assertThrows(IllegalArgumentException::class.java) { QueuedChatRequest.fromJson(malformed) }
    }

    @Test fun restartPayloadCannotAcquireAnotherToolOrCloudAndDeviceGrants() {
        assertThrows(IllegalArgumentException::class.java) { request.copy(scheduledReadTool="save_note") }
        assertThrows(IllegalArgumentException::class.java) { request.copy(scheduledReadTool="read_webpage") }
        assertThrows(IllegalArgumentException::class.java) { request.copy(modelId="auto") }
        assertThrows(IllegalArgumentException::class.java) { request.copy(pcDataBinding="b".repeat(64)) }
        assertThrows(IllegalArgumentException::class.java) { request.copy(pcImageRecoveryAllowed=true) }
    }
}
