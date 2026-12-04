package com.user.localagent.scheduling

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.user.localagent.AppContainer
import com.user.localagent.FailureLog
import com.user.localagent.LocalAgentApplication
import com.user.localagent.QueuedChatRequest
import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.core.ScheduledGmailBinding
import com.user.localagent.core.ScheduledReadRequest
import com.user.localagent.core.ScheduledReadToolCatalog
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class ScheduledReadWork(private val context: Context, private val app: AppContainer) {
    private val recovery = ScheduledReadRecovery(
        pendingStatus = { id -> app.repository.chat.run(id)
            ?.takeUnless { it.errorCode == ScheduledReadPolicy.STOP_REQUESTED }?.status },
        arm = ::arm,
    )

    suspend fun execute(call: ToolCall, registrationRunId: String, gmail: ScheduledGmailBinding? = null): ToolResult = withContext(Dispatchers.IO) {
        ScheduledReadToolCatalog.validate(call)
        fun text(key: String) = call.arguments.getValue(key).jsonPrimitive.content
        when (call.name) {
            ScheduledReadToolCatalog.CREATE -> {
                check(ScheduledReadToolCatalog.gmailQuery(call) == gmail?.query)
                if (gmail != null) check(com.user.localagent.connections.ConnectionHub.get(context).matchesScheduledGmail(gmail)) {
                    "승인한 Gmail 연결이 변경되었습니다."
                }
                val due = OffsetDateTime.parse(text("datetime")).toInstant().toEpochMilli()
                val daily = ScheduledReadToolCatalog.dailySchedule(call)
                val record = app.repository.chat.scheduleRead(registrationRunId, text("title").trim(), text("prompt"),
                    due, text("readTool"), ScheduledReadToolCatalog.clockReceiptOnly(call), daily, gmail)
                if (record.status == ScheduledReadPolicy.SCHEDULED) {
                    try {
                        rearm(record.id, due)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        FailureLog.record(context, "scheduled_read_register", error, "schedule_rearm_failed")
                        return@withContext receipt(call, record.id, record.status, ScheduledReadPolicy.REGISTRATION_PENDING_LABEL,
                            verification = VerificationState.PREPARED)
                    }
                    val status = checkNotNull(app.repository.chat.run(record.id)).status
                    val summary = if (status == ScheduledReadPolicy.SCHEDULED) "예약 등록 확인 · 실행 결과는 원래 대화에서 확인"
                        else "기존 예약 상태 확인"
                    receipt(call, record.id, status, summary)
                } else {
                    receipt(call, record.id, record.status, "기존 예약의 현재 상태를 확인했습니다.")
                }
            }
            ScheduledReadToolCatalog.LIST -> {
                val (entries, nextOffset) = app.repository.chat.listScheduledReads(registrationRunId,
                    ScheduledReadToolCatalog.listLimit(call), ScheduledReadToolCatalog.listOffset(call))
                ToolResult(call.id, true, buildJsonObject {
                    put("reservations", buildJsonArray {
                        val zone = ZoneId.systemDefault()
                        entries.forEach { entry ->
                            add(buildJsonObject {
                                put("scheduleId", entry.id)
                                put("title", entry.title)
                                if (entry.needsGmailReconnect) {
                                    put("status", "paused")
                                    put("reason", "Gmail 연결 확인 필요")
                                } else {
                                    put("status", "scheduled")
                                    put("scheduledAt", Instant.ofEpochMilli(entry.dueAt).atZone(zone).toOffsetDateTime().toString())
                                }
                                entry.daily?.let { put("dailyTime", it.time); put("dailyZone", it.zoneId) }
                            })
                        }
                    })
                    nextOffset?.let { put("nextOffset", it) }
                    put("systemRegistrationVerified", false)
                    put("runResultVerified", false)
                }.toString(), VerificationState.VERIFIED, "이 대화에 저장된 예약 확인")
            }
            ScheduledReadToolCatalog.CANCEL -> {
                val id = text("scheduleId")
                val stopped = recovery.cancel { app.scopedRuns.cancelScheduledRead(registrationRunId, id) }
                val record = stopped.registration
                scheduledReadCancellationReceipt(
                    call, id, record.status, record.errorCode == ScheduledReadPolicy.STOP_REQUESTED,
                    cancelSystemWork = {
                        val manager = WorkManager.getInstance(context)
                        manager.cancelUniqueWork(id).await()
                        manager.cancelAllWorkByTag(dailyTag(id)).await()
                        stopped.occurrence?.let { manager.cancelUniqueWork(it.id).await() }
                    },
                    onUnconfirmed = { error ->
                        FailureLog.record(context, "scheduled_read_cancel", error, "system_cleanup_unconfirmed")
                    },
                    occurrenceStopping = stopped.occurrence?.let {
                        it.errorCode == ScheduledReadPolicy.STOP_REQUESTED && it.status in setOf("running", "waiting_approval")
                    } == true,
                )
            }
            else -> error("지원하지 않는 읽기 예약 작업입니다.")
        }
    }

    suspend fun restore(rebaseClock: Boolean = false): Boolean =
        restoreScheduledEntries(app.repository.chat.pendingScheduledReadWakeups(), { (id, due) ->
            rearm(id, due, rebaseClock)
        }) { error ->
            FailureLog.record(context, "scheduled_read_restore", error, "schedule_rearm_failed")
        }

    internal suspend fun rearm(id: String, dueAt: Long, rebaseClock: Boolean = false) =
        recovery.rearm(id, dueAt, rebaseClock)

    internal suspend fun deliverDaily(id: String, dueAt: Long): Boolean {
        val dispatch = app.repository.chat.promoteDailyScheduledRead(id, dueAt)
        if (dispatch.early) return true
        dispatch.occurrenceId?.let { app.scopedRuns.deliverScheduledRead(it) }
        dispatch.nextDueAt?.let { rearm(id, it) }
        // Keep the worker alive while the admitted run is waiting for its turn or producing its reply.
        dispatch.occurrenceId?.let { app.repository.chat.awaitScheduledRead(it) }
        return false
    }

    private suspend fun arm(id: String, time: Long, refreshDelay: Boolean) = withContext(Dispatchers.IO) {
        val record = app.repository.chat.run(id)
        val registration = record?.takeIf { it.status == ScheduledReadPolicy.SCHEDULED }
            ?.let { Json.decodeFromString<ScheduledReadRequest>(it.contextJson) }
        val dailyDue = registration?.takeIf { it.daily != null }?.atEpochMillis
        val needsNetwork = if (registration != null) registration.gmail != null else record?.let {
            runCatching { QueuedChatRequest.fromJson(it.contextJson).scheduledGmail != null }.getOrDefault(false)
        } == true
        val key = if (dailyDue == null) id else "$id-at-$dailyDue"
        val input = if (dailyDue == null) workDataOf(INPUT_ID to id) else workDataOf(INPUT_ID to id, INPUT_DUE to dailyDue)
        val builder = OneTimeWorkRequestBuilder<ScheduledReadWorker>()
            .setInputData(input)
            .setInitialDelay(((dailyDue ?: time) - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
        if (needsNetwork) builder.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        if (dailyDue != null) builder.addTag(dailyTag(id))
        check(withTimeoutOrNull(5_000) {
            val policy = if (refreshDelay) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(key, policy, builder.build()).await()
            true
        } == true) { "scheduled_read_arm_timeout" }
    }

    private fun receipt(call: ToolCall, id: String, status: String, summary: String,
        verification: VerificationState = VerificationState.VERIFIED) = ToolResult(
        call.id, true, buildJsonObject {
            put("scheduleId", id); put("status", status); put("runResultVerified", false)
        }.toString(), verification, summary,
    )

    companion object {
        const val INPUT_ID = "scheduledReadId"
        const val INPUT_DUE = "scheduledReadDueAt"
        private fun dailyTag(id: String) = "daily-reads-$id"
    }
}

class ScheduledReadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(ScheduledReadWork.INPUT_ID)?.takeIf(ScheduledReadPolicy::isId) ?: return Result.failure()
        val app = (applicationContext as? LocalAgentApplication)?.container ?: return Result.failure()
        return try {
            val dueAt = inputData.getLong(ScheduledReadWork.INPUT_DUE, 0L)
            if (dueAt > 0) {
                if (app.scheduledReads.deliverDaily(id, dueAt)) Result.retry() else Result.success()
            } else if (app.scopedRuns.deliverScheduledRead(id)) Result.retry() else {
                app.repository.chat.awaitScheduledRead(id)
                Result.success()
            }
        } catch (cancelled: CancellationException) {
            // WorkManager owns this observer. The coordinator owns the execution and the
            // cancel action records the owner's stop in Room before stopping that execution.
            throw cancelled
        } catch (error: Exception) {
            FailureLog.record(applicationContext, "scheduled_read_dispatch", error, "schedule_dispatch_failed")
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }
}

internal suspend fun <T> restoreScheduledEntries(
    entries: Iterable<T>,
    restore: suspend (T) -> Unit,
    onFailure: (Exception) -> Unit,
): Boolean {
    var restored = true
    for (entry in entries) {
        try {
            restore(entry)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            restored = false
            onFailure(error)
        }
    }
    return restored
}

internal class ScheduledReadRecovery(
    private val pendingStatus: suspend (String) -> String?,
    private val arm: suspend (String, Long, Boolean) -> Unit,
) {
    private val mutex = Mutex()

    suspend fun rearm(id: String, time: Long, rebaseClock: Boolean = false) = mutex.withLock {
        // A snapshot can predate cancellation or dispatch. A dispatched run keeps its observer.
        when (pendingStatus(id)) {
            ScheduledReadPolicy.SCHEDULED -> arm(id, time, rebaseClock)
            "queued", "running" -> arm(id, 0L, false)
            else -> Unit
        }
    }

    suspend fun <T> cancel(action: suspend () -> T): T = mutex.withLock { action() }
}


internal suspend fun scheduledReadCancellationReceipt(
    call: ToolCall,
    id: String,
    status: String,
    stopRequested: Boolean,
    cancelSystemWork: suspend () -> Unit,
    onUnconfirmed: (Exception?) -> Unit,
    timeoutMillis: Long = 5_000L,
    occurrenceStopping: Boolean = false,
): ToolResult {
    val stopping = (stopRequested && status in setOf("running", "waiting_approval")) || occurrenceStopping
    val cleanup = if (status == "cancelled" || stopping) {
        val confirmed = try {
            val finished = withTimeoutOrNull(timeoutMillis) {
                cancelSystemWork()
                true
            } == true
            if (!finished) onUnconfirmed(null)
            finished
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onUnconfirmed(failure)
            false
        }
        if (confirmed) "confirmed" else "unconfirmed"
    } else "not_requested"
    val summary = when {
        stopping -> "진행 중인 실행에 중지를 요청했습니다. 최종 상태는 원래 대화에서 확인할 수 있습니다."
        status == "cancelled" -> "해당 예약이 취소된 상태를 확인했습니다."
        else -> "이미 끝난 예약입니다. 기존 결과와 상태를 유지했습니다."
    } + if (cleanup == "unconfirmed") " Android 예약 작업 정리는 아직 확인하지 못했습니다." else ""
    return ToolResult(
        call.id, true, buildJsonObject {
            put("scheduleId", id)
            put("status", if (stopping) "stop_requested" else status)
            if (occurrenceStopping && status == "cancelled") put("futureOccurrencesCancelled", true)
            put("runResultVerified", false)
            put("systemCleanup", cleanup)
        }.toString(), VerificationState.VERIFIED, summary,
    )
}
