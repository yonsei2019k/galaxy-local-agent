package com.user.localagent

import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.data.ChatRunRecord
import com.user.localagent.externalagent.ExternalAgentSettings
import com.user.localagent.voice.RunKeepAliveRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ChatWorkerAdmissionTest {
    @Test fun anotherRoomCanStartWhileTheFirstRoomRemainsActive() {
        assertEquals(1, ChatWorkerAdmission.nextRunnableIndex(listOf("room-a", "room-b"), listOf("room-a")))
    }
    @Test fun twoActiveRequestsBoundAdmissionRegardlessOfWhichResourceTheyAreWaitingFor() {
        assertNull(ChatWorkerAdmission.nextRunnableIndex(listOf("room-c"), listOf("room-a", "room-b")))
    }
    @Test fun aRoomCannotOvertakeItsOwnEarlierRequest() {
        assertNull(ChatWorkerAdmission.nextRunnableIndex(listOf("room-a", "room-a"), listOf("room-a")))
        assertEquals(0, ChatWorkerAdmission.nextRunnableIndex(listOf("room-a", "room-a"), emptyList()))
    }
    @Test fun completionReleasesOnlyItsRoomAndPreservesQueueOrderAcrossTheRemainingRoom() {
        val queued = listOf("room-a", "room-b", "room-c")
        assertNull(ChatWorkerAdmission.nextRunnableIndex(queued, listOf("room-a", "room-b")))
        assertEquals(0, ChatWorkerAdmission.nextRunnableIndex(queued, listOf("room-b")))
        assertEquals(1, ChatWorkerAdmission.nextRunnableIndex(queued, listOf("room-a")))
    }

    private val request = QueuedChatRequest("run-a", "room-a", "branch", null, "합성 요청",
        ExternalAgentSettings.MODEL_ID, false, emptyList(), "user-a",
        capturedPcRevision = 7, allowExternalAgent = true, externalAgentRevision = 4)

    private fun queued(value: QueuedChatRequest) = ChatRunRecord(id = value.runId, threadId = value.threadId,
        branchId = value.branchId, userMessageId = value.userMessageId, modelId = value.modelId, contextJson = value.toJson())

    @Test fun restoredCloudQueueStartsTrackingOnceBeforeItsOriginalRequestRuns() = runBlocking {
        val row = queued(request)
        // Older rows may omit optional local fields while carrying an explicit cloud grant.
        val oldContext = Json.parseToJsonElement(row.contextJson).jsonObject - "pcImageRecoveryAllowed"
        val saved = row.copy(contextJson = JsonObject(oldContext).toString())
        val restored = QueuedChatRequest.fromJson(saved.contextJson)
        val registry = RunKeepAliveRegistry { 0 }
        val starts = mutableListOf<String>()
        lateinit var token: String
        suspend fun attach() = ChatWorkerAdmission.reattachQueuedChat(restored, registry.snapshot(row.id),
            loadRow = { saved }, sourceStillLive = { it == saved }, track = {
                starts += restored.runId
                token = checkNotNull(registry.begin(restored.runId))
            })
        attach()
        attach()
        registry.acknowledge(row.id, token, true)
        attach()
        assertEquals(listOf(row.id), starts)
        assertTrue(registry.snapshot(row.id).active)
        assertEquals(request, restored)
    }

    @Test fun cancelledStartedChangedAndUncertainRowsCannotReattach() = runBlocking {
        val row = queued(request)
        val context = Json.parseToJsonElement(row.contextJson).jsonObject
        val withJournal = JsonObject(context + ("sharedEngineState" to JsonObject(emptyMap()))).toString()
        val legacy = JsonObject(context - "allowTools").toString()
        val edited = JsonObject(context + ("text" to JsonPrimitive("바뀐 요청"))).toString()
        val receipt = RunKeepAliveRegistry { 0 }.snapshot(row.id)
        for (unavailable in listOf(null, row.copy(status = "cancelled"), row.copy(startedAt = 1),
                row.copy(branchId = "other"), row.copy(userMessageId = "other"), row.copy(errorCode = "owner_cancelled"),
                row.copy(contextJson = withJournal), row.copy(contextJson = legacy), row.copy(contextJson = edited))) {
            ChatWorkerAdmission.reattachQueuedChat(request, receipt, { unavailable }, { true }) { fail("stale queue") }
        }
        ChatWorkerAdmission.reattachQueuedChat(request, receipt, { row }, { false }) { fail("revoked source") }
    }

    @Test fun missingGrantScheduledReadsAndOwnerHandoffsKeepTheirOwnAdmission() = runBlocking {
        for (value in listOf(request.copy(allowExternalAgent = false, externalAgentRevision = null),
                request.copy(allowTools = false), request.copy(browserAuthParentRunId = "parent"),
                request.copy(runId = ScheduledReadPolicy.ID_PREFIX + "f".repeat(64)))) {
            ChatWorkerAdmission.reattachQueuedChat(value, RunKeepAliveRegistry { 0 }.snapshot(value.runId),
                { queued(value) }, { true }) { fail("not an ordinary captured request") }
        }
        val registry = RunKeepAliveRegistry { 0 }
        val token = checkNotNull(registry.begin(request.runId))
        registry.acknowledge(request.runId, token, false, "FOREGROUND_START_REJECTED")
        ChatWorkerAdmission.reattachQueuedChat(request, registry.snapshot(request.runId),
            { queued(request) }, { true }) { fail("retry after Android rejected service start") }
    }
}
