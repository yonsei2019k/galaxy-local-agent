package com.user.localagent.diagnostics

import androidx.room.withTransaction
import com.user.localagent.data.LocalDatabase
import com.user.localagent.data.WorkTraceCodec
import com.user.localagent.data.WorkTraceStore
import kotlinx.serialization.json.*

/** Read the public event types and outcomes attached to a visible chat run. No arguments or prose. */
internal object HeadlessWorkHistory {
    private val id = Regex("[A-Za-z0-9_-]{1,128}")
    private val eventId = Regex("trace-[a-f0-9]{64}")

    suspend fun read(database: LocalDatabase, path: List<String>): JsonObject {
        if (path.size !in 6..7 || !path.subList(2, 5).all(id::matches)) return HeadlessChatHistory.error("INVALID_REQUEST")
        val thread = path[2]
        val branch = path[3]
        val run = path[4]
        val limit = path[5].toIntOrNull()?.takeIf { it in 1..60 } ?: return HeadlessChatHistory.error("INVALID_REQUEST")
        val cursor = path.getOrNull(6)
        if (cursor != null && !eventId.matches(cursor)) return HeadlessChatHistory.error("INVALID_REQUEST")
        return database.withTransaction {
            val status = database.openHelper.readableDatabase.query("""
                SELECT r.status FROM chat_runs r JOIN chat_threads t ON t.id=r.threadId
                JOIN chat_branches b ON b.id=r.branchId AND b.threadId=t.id
                WHERE t.id=? AND b.id=? AND r.id=? AND t.deletedAt IS NULL AND b.deletedAt IS NULL
                AND EXISTS (SELECT 1 FROM chat_branch_messages ref JOIN messages m ON m.id=ref.messageId
                    WHERE ref.branchId=b.id AND m.threadId=t.id AND ((m.id=r.userMessageId AND m.role='user')
                    OR (m.runId=r.id AND m.role='assistant')))
            """.trimIndent(), arrayOf(thread,branch,run)).use { if (it.moveToFirst()) it.getString(0) else null }
                ?: return@withTransaction HeadlessChatHistory.error("NOT_FOUND")
            val anchor = cursor?.let { key ->
                database.dao().toolRunById(key)?.takeIf { it.name == WorkTraceStore.ROW_NAME && it.threadId == thread && it.runId == run && it.summary.isNotBlank() }
                    ?: return@withTransaction HeadlessChatHistory.error("NOT_FOUND")
            }
            val rows = database.chatDao().workTracePage(thread, run, anchor?.at, anchor?.id, limit + 1)
            val events = rows.take(limit).map(WorkTraceCodec::decode)
            if (events.any { it.binding.branchId != branch }) return@withTransaction HeadlessChatHistory.error("READ_FAILED")
            buildJsonObject {
                put("schemaVersion", 1); put("threadId", thread); put("branchId", branch); put("runId", run); put("status", status)
                put("events", buildJsonArray { for (record in events.asReversed()) add(buildJsonObject {
                    put("id", record.id); put("at", record.atEpochMillis)
                    put("kind", record.event.kind.name); put("code", record.event.code.name)
                    record.event.evidence?.let { put("evidence", it.name) }
                }) })
                put("nextCursor", if (rows.size > limit) JsonPrimitive(events.last().id) else JsonNull)
            }
        }
    }
}
