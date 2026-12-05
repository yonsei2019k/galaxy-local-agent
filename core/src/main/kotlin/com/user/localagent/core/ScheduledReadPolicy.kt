package com.user.localagent.core

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import com.user.localagent.core.connections.GmailHeadlineRead
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
data class ScheduledReadScope(
    val threadId: String, val branchId: String, val projectId: String?,
    val threadRevision: Long, val projectRevision: Long,
)

/** A fixed civil time and zone, independent of device zone changes or yesterday's dispatch delay. */
@Serializable
data class DailyReadSchedule(val time: String, val zoneId: String) {
    init {
        require(time.length in 5..18)
        val parsed = LocalTime.parse(time)
        require(parsed.toString() == time && parsed.nano % 1_000_000 == 0)
        require(zoneId.length in 1..80)
        ZoneId.of(zoneId)
    }

    fun timeOnCurrentDate(epochMillis: Long): Long {
        val zone = ZoneId.of(zoneId)
        val date = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
        return date.atTime(LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()
    }

    fun nextAfter(epochMillis: Long): Long {
        val now = Instant.ofEpochMilli(epochMillis)
        val zone = ZoneId.of(zoneId)
        val date = now.atZone(zone).toLocalDate()
        val localTime = LocalTime.parse(time)
        val nextToday = date.atTime(localTime).atZone(zone).toInstant()
        val next = if (nextToday.isAfter(now)) nextToday else date.plusDays(1).atTime(localTime).atZone(zone).toInstant()
        return next.toEpochMilli()
    }
}

@Serializable
data class ScheduledGmailBinding(val query: String, val principal: String, val generation: Long) {
    init {
        require(query.isNotBlank() && query.length <= 500 && query.none(Char::isISOControl))
        require(principal.matches(Regex("[a-f0-9]{64}")) && generation > 0)
    }
}

@Serializable
data class ScheduledReadRequest(
    val title: String, val prompt: String, val atEpochMillis: Long, val tool: String, val scope: ScheduledReadScope,
    val clockReceiptOnly: Boolean = false,
    val daily: DailyReadSchedule? = null,
    val lastDailyOccurrenceAt: Long? = null,
    val gmail: ScheduledGmailBinding? = null,
) {
    init {
        require(!clockReceiptOnly || tool == ScheduledReadPolicy.CLOCK_TOOL)
        require(lastDailyOccurrenceAt == null || (daily != null && lastDailyOccurrenceAt < atEpochMillis))
        require((gmail != null) == (tool == ScheduledReadPolicy.GMAIL_TOOL))
        require(gmail == null || daily != null)
    }

    fun idFor(registrationRunId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val originalFields = listOf(registrationRunId, scope.threadId, scope.branchId, atEpochMillis.toString(), tool, title, prompt)
        val clockFields = if (clockReceiptOnly) originalFields + "clock-receipt-v1" else originalFields
        val timedFields = daily?.let { clockFields + listOf("daily-read-v1", it.time, it.zoneId) } ?: clockFields
        val fields = gmail?.let { timedFields + listOf(it.query, it.principal, it.generation.toString()) } ?: timedFields
        fields.forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(bytes)
        }
        return ScheduledReadPolicy.ID_PREFIX + digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun allows(current: ScheduledReadScope?, requestedTool: String, disabled: Set<String>): Boolean =
        current == scope && requestedTool == tool && tool in ScheduledReadPolicy.readTools && tool !in disabled

    fun admission(status: String, now: Long, current: ScheduledReadScope?, disabled: Set<String>): ScheduledReadAdmission = when {
        status != ScheduledReadPolicy.SCHEDULED -> ScheduledReadAdmission.CLOSED
        now < atEpochMillis -> ScheduledReadAdmission.WAIT
        !allows(current, tool, disabled) -> ScheduledReadAdmission.REVOKED
        else -> ScheduledReadAdmission.READY
    }
}

enum class ScheduledReadAdmission { CLOSED, WAIT, REVOKED, READY }
enum class ScheduledReadCancellation { CANCEL_BEFORE_START, REQUEST_STOP, CLOSED }

object ScheduledReadPolicy {
    const val ID_PREFIX = "scheduled-read-"
    const val SCHEDULED = "scheduled"
    const val STOP_REQUESTED = "scheduled_owner_stop"
    const val WORKER_STOPPED = "scheduled_worker_stopped"
    const val CLOCK_TOOL = "get_current_datetime"
    const val GMAIL_TOOL = GmailHeadlineRead.NAME
    const val GMAIL_SERIES_RECONNECT = "scheduled_gmail_series_connection_changed"
    const val REGISTRATION_PENDING_LABEL = "예약 저장됨 · 휴대폰 실행 등록 확인 중"
    val localReads = setOf(CLOCK_TOOL, "search_notes", "read_note", "list_reminders")
    val readTools = localReads + GMAIL_TOOL

    val gmailRetryDelaysMs: List<Long> = listOf(15_000L, 60_000L)
    const val GMAIL_RETRY_WINDOW_MS = 15 * 60_000L

    fun mayRetryGmail(result: ToolResult): Boolean =
        !result.success && result.verification == VerificationState.FAILED &&
            result.verificationSummary == GmailHeadlineRead.TRANSIENT_FAILURE
    fun gmailBrief(result: ToolResult): String? {
        if (!result.success || result.verification != VerificationState.VERIFIED) return null
        val fields = runCatching { Json.parseToJsonElement(result.content) as? JsonObject }.getOrNull() ?: return null
        if (fields["service"] != JsonPrimitive("gmail") || fields["sourceRevalidated"] != JsonPrimitive(true)) return null
        val rows = fields["data"] as? JsonArray ?: return null
        val missed = (fields["notRetrieved"] as? JsonPrimitive)?.intOrNull ?: return null
        if (rows.size > GmailHeadlineRead.LIMIT || missed < 0) return null
        fun safeField(row: JsonObject, field: String): String? = (row[field] as? JsonPrimitive)?.takeIf { it.isString }
            ?.content?.filterNot(Char::isISOControl)?.take(512)?.takeIf(String::isNotBlank)
            ?.replace(Regex("[\\\\`*_{}\\[\\]()<>#|]")) { "\\" + it.value }
        return buildString {
            append("Gmail 제목 ${rows.size}통")
            for (item in rows) {
                val row = item as? JsonObject ?: return null
                append("\n- ").append(safeField(row, "subject") ?: "제목 없음")
                listOfNotNull(safeField(row, "from"), safeField(row, "date")).forEach { append(" · ").append(it) }
            }
            if (missed > 0) append("\n확인하지 못한 메일 ${missed}통")
            if (fields["hasMore"] == JsonPrimitive(true)) append("\n추가 검색 결과 있음")
            if (fields["deferredReason"] != null) append("\nGmail 조회 한도 또는 일시 대기")
        }
    }

    fun occurrenceId(seriesId: String, dueAt: Long): String {
        require(isId(seriesId))
        val digest = MessageDigest.getInstance("SHA-256").digest("daily-read-occurrence:$seriesId:$dueAt".toByteArray())
        return ID_PREFIX + digest.joinToString("") { "%02x".format(it) }
    }

    fun isId(value: String): Boolean = value.length == ID_PREFIX.length + 64 &&
        value.startsWith(ID_PREFIX) && value.drop(ID_PREFIX.length).all { it in '0'..'9' || it in 'a'..'f' }

    fun cancellation(status: String): ScheduledReadCancellation = when (status) {
        SCHEDULED, "queued" -> ScheduledReadCancellation.CANCEL_BEFORE_START
        "running", "waiting_approval" -> ScheduledReadCancellation.REQUEST_STOP
        else -> ScheduledReadCancellation.CLOSED
    }
}

object ScheduledReadToolCatalog {
    const val CREATE = "schedule_agent_task"
    const val CANCEL = "cancel_scheduled_agent_task"
    const val LIST = "list_scheduled_agent_tasks"
    val names = setOf(CREATE, CANCEL, LIST)
    const val CLOCK_RECEIPT_ONLY = "clockReceiptOnly"
    const val DAILY_ZONE = "dailyZone"
    const val GMAIL_QUERY = "gmailQuery"
    val definitions = listOf(
        ToolDefinition(CREATE, Risk.MEDIUM, mapOf(
            "title" to Argument("string", true, 120, "Short label for the scheduled read."),
            "prompt" to Argument("string", true, 2000, "Complete original request to execute at the scheduled time, or each day if the owner requested daily execution."),
            "datetime" to Argument("string", true, 80, "Future time as an ISO datetime with offset."),
            "readTool" to Argument("string", true, 64, "One allowed read: get_current_datetime, search_notes, read_note, list_reminders, or list_gmail_headlines for a daily title briefing from a connected Gmail account."),
            GMAIL_QUERY to Argument("string", false, 500, "Required for list_gmail_headlines. Exact Gmail search filter for each execution. Use recent mail and the explicitly requested topic or senders."),
            DAILY_ZONE to Argument("string", false, 80, "Only for an explicitly requested daily schedule: exact named time zone such as Asia/Seoul. Use the first occurrence's intended local clock time in datetime."),
            CLOCK_RECEIPT_ONLY to Argument("boolean", false, description = "True only if the user requested just the device date/time at execution, with no conditions, formatting, calculation, comparison or other work. The approved clock value will be delivered as-is without asking the model again."),
        ), "After owner approval, schedule an on-device read in this conversation. Omit dailyZone for a single occurrence. Daily reads use the same approved local tool. Registration does not verify future execution."),
        ToolDefinition(CANCEL, Risk.MEDIUM, mapOf(
            "scheduleId" to Argument("string", true, 80, "Schedule ID from the original conversation's registration receipt."),
        ), "After owner approval, cancel a local read scheduled from this conversation. If started, request stop for its exact run."),
        ToolDefinition(LIST, Risk.LOW, mapOf(
            "offset" to Argument("integer", false, description = "Use the previous page's nextOffset; defaults to 0."),
            "limit" to Argument("integer", false, description = "Return 1–20 saved registrations; defaults to 10."),
        ), "List active and reconnect-paused read schedules saved in this conversation only, newest registrations first. " +
            "Use the observed ID to select a cancellation target. A saved registration does not verify Android queue registration or execution."),
    )

    fun dailySchedule(call: ToolCall): DailyReadSchedule? {
        val zone = call.arguments[DAILY_ZONE]?.jsonPrimitive?.content ?: return null
        val first = OffsetDateTime.parse(call.arguments.getValue("datetime").jsonPrimitive.content)
        require(first.offset in ZoneId.of(zone).rules.getValidOffsets(first.toLocalDateTime())) {
            "예약 시각의 시차가 선택한 시간대와 다릅니다."
        }
        return DailyReadSchedule(first.toLocalTime().toString(), zone)
    }

    fun listOffset(call: ToolCall): Int = (call.arguments["offset"]?.jsonPrimitive?.int ?: 0)
        .also { require(it in 0..Int.MAX_VALUE - 20) }

    fun listLimit(call: ToolCall): Int = (call.arguments["limit"]?.jsonPrimitive?.int ?: 10)
        .also { require(it in 1..20) }

    fun clockReceiptOnly(call: ToolCall): Boolean =
        call.arguments[CLOCK_RECEIPT_ONLY]?.jsonPrimitive?.let { !it.isString && it.content == "true" } ?: false

    fun gmailQuery(call: ToolCall): String? = if (call.name == CREATE)
        call.arguments[GMAIL_QUERY]?.jsonPrimitive?.content else null

    fun validate(call: ToolCall) {
        fun text(key: String) = call.arguments.getValue(key).jsonPrimitive.content
        when (call.name) {
            CREATE -> {
                require(text("title").isNotBlank() && text("prompt").isNotBlank())
                require(text("title").none { it.isISOControl() } && '\u0000' !in text("prompt"))
                val tool = text("readTool")
                require(tool in ScheduledReadPolicy.readTools)
                val query = gmailQuery(call)
                require((query != null) == (tool == ScheduledReadPolicy.GMAIL_TOOL))
                require(query == null || (query.isNotBlank() && query.none(Char::isISOControl) && DAILY_ZONE in call.arguments))
                require(!clockReceiptOnly(call) || tool == ScheduledReadPolicy.CLOCK_TOOL)
                OffsetDateTime.parse(text("datetime"))
                dailySchedule(call)
            }
            CANCEL -> require(ScheduledReadPolicy.isId(text("scheduleId")))
            LIST -> { listOffset(call); listLimit(call) }
        }
    }
}
