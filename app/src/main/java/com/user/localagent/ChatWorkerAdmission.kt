package com.user.localagent

import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.data.ChatRunRecord
import com.user.localagent.externalagent.ExternalAgentSettings
import com.user.localagent.voice.RunKeepAlivePhase
import com.user.localagent.voice.RunKeepAliveReceipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Room ordering is independent of model routing. Resource leases separately limit PC/phone to one each. */
internal object ChatWorkerAdmission {
    const val MAX_ACTIVE = 2
    fun nextRunnableIndex(queuedThreadIds: List<String>, activeThreadIds: Collection<String>): Int? {
        if (activeThreadIds.size >= MAX_ACTIVE) return null
        return queuedThreadIds.indexOfFirst { it !in activeThreadIds }.takeIf { it >= 0 }
    }

    /** A process restart loses the foreground receipt even if the original request never left its queue. */
    suspend fun reattachQueuedChat(
        request: QueuedChatRequest,
        receipt: RunKeepAliveReceipt,
        loadRow: suspend () -> ChatRunRecord?,
        sourceStillLive: suspend (ChatRunRecord) -> Boolean,
        track: () -> Unit,
    ) {
        if (receipt.runId != request.runId || receipt.phase != RunKeepAlivePhase.FAILED ||
            receipt.reason != "FOREGROUND_NOT_REQUESTED") return
        if (!request.allowTools || request.goal != null || request.continuation != null ||
            request.browserAuthParentRunId != null || request.scheduledReadTool != null ||
            ScheduledReadPolicy.isId(request.runId) || request.previousSteps.isNotEmpty() ||
            request.readbackObligations != null) return
        if (ExternalAgentSettings.isCloud(request.modelId) && !request.allowExternalAgent) return
        val row = loadRow() ?: return
        if (row.status != "queued" || row.startedAt != null || row.finishedAt != null || row.errorCode != null ||
            row.id != request.runId || row.threadId != request.threadId || row.branchId != request.branchId ||
            row.projectId != request.projectId || row.userMessageId != request.userMessageId ||
            row.modelId != request.modelId || row.thinking != request.thinking) return
        // Only a pristine submission envelope may acquire this receipt. In-flight markers,
        // native journals, old missing grants and changes since restoration stay with their existing paths.
        val stored = Json.parseToJsonElement(row.contextJson).jsonObject
        val submission = Json.parseToJsonElement(request.toJson()).jsonObject
        if (stored["allowTools"] != JsonPrimitive(true) || stored.any { (key, value) -> submission[key] != value } ||
            QueuedChatRequest.fromJson(row.contextJson) != request) return
        if (sourceStillLive(row)) track()
    }
}
