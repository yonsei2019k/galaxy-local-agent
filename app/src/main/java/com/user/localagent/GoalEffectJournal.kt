package com.user.localagent

import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolRegistry
import com.user.localagent.core.ToolResult
import com.user.localagent.core.WorkSegments
import com.user.localagent.data.ChatRunRecord
import com.user.localagent.externalagent.ExternalAgentContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal const val GOAL_PRE_DISPATCH_APPROVAL="hostGoalPreDispatchApproval"
internal const val GOAL_ADMISSION="hostGoalAdmittedBeforeDispatch"
internal const val GOAL_SAVED_APPROVAL="hostGoalSavedApproval"

internal class GoalApprovalWaiting:CancellationException()

internal data class GoalSavedApproval(val call:ToolCall,val review:String?) {
    fun json():JsonObject=buildJsonObject {
        put("id",call.id);put("tool",call.name);put("arguments",call.arguments);put("review",review)
    }
    companion object {
        fun read(context:JsonObject):GoalSavedApproval?=runCatching {
            val saved=context[GOAL_SAVED_APPROVAL] as? JsonObject ?: return@runCatching null
            require(saved.keys==setOf("id","tool","arguments","review"))
            fun field(key:String)=(saved[key] as? JsonPrimitive)?.takeIf {it.isString}?.content
            val id=checkNotNull(field("id"))
            require(id.isNotBlank()&&id.length<=100)
            val call=ToolCall(id,checkNotNull(field("tool")),saved.getValue("arguments").jsonObject)
            ToolRegistry.validate(call)
            val review=field("review")
            require((review==null&&saved["review"]==JsonNull)||review!=null&&review.length<=12_000)
            GoalSavedApproval(call,review)
        }.getOrNull()
    }
}

/** A parked approval carries no reusable approval decision and cannot settle a dispatched effect. */
internal fun goalApprovalCanPark(row:ChatRunRecord):Boolean = runCatching {
    if(row.errorCode==GOAL_STOP_REQUESTED)return@runCatching false
    val context=Json.parseToJsonElement(row.contextJson).jsonObject
    if(GoalSavedApproval.read(context)==null)return@runCatching false
    val request=QueuedChatRequest.fromJson(row.contextJson)
    val segment=request.goalSegment?:return@runCatching false
    !goalNativeEffectsUnresolved(row.copy(status="paused",errorCode=GOAL_OWNER_INPUT),segment.scopeKey,true)
}.getOrDefault(false)

internal fun goalApprovalNotDispatched(native:JsonObject,call:ToolCall):Boolean {
    if(native["inFlight"]!=JsonNull||native["inFlightTool"]!=JsonNull)return false
    val events=native["events"] as? JsonArray ?:return false
    fun kind(index:Int)=(events.getOrNull(index) as? JsonObject)?.get("kind") as? JsonObject
    return kind(events.lastIndex-1)==buildJsonObject {
        put("type","tool_started");put("effect_id",call.id);put("tool",call.name)
    }&&kind(events.lastIndex)==buildJsonObject {
        put("type","tool_finished");put("effect_id",call.id);put("state","not_applied")
    }
}

internal fun recordGoalAdmission(row:ChatRunRecord):String {
    val request=QueuedChatRequest.fromJson(row.contextJson)
    check(row.startedAt==null&&request.runId==row.id&&request.goalSegment!=null&&
        request.continuation==null&&request.previousSteps.size==request.goalReadbackSeedCount)
    val context=Json.parseToJsonElement(row.contextJson).jsonObject
    check(GOAL_ADMISSION !in context && "sharedEngineState" !in context)
    return JsonObject(context+mapOf(GOAL_ADMISSION to JsonPrimitive(row.id),"goalActiveMs" to JsonPrimitive(0L)))
        .toString().also {check(it.length<=2_000_000)}
}

internal fun goalAdmissionProvesNoDispatch(row:ChatRunRecord,request:QueuedChatRequest,context:JsonObject,scopeKey:String):Boolean =
    goalParentRestarted(row)&&row.startedAt!=null&&request.goalSegment?.scopeKey==scopeKey&&request.runId==row.id&&
        context[GOAL_ADMISSION]==JsonPrimitive(row.id)&&
        request.previousSteps.size==request.goalReadbackSeedCount&&
        listOf("sharedEngineState","localGoalJournal",GOAL_PRE_DISPATCH_APPROVAL,
            InterruptedGoalFileCheck.KEY,GOAL_LAUNCH_COMMIT).none {it in context}

internal fun goalPreDispatchApproval(native:JsonObject,context:JsonObject):Pair<String,String>? {
    val marker=context[GOAL_PRE_DISPATCH_APPROVAL] as? JsonObject ?: return null
    if(marker.keys!=setOf("callId","tool")||marker["callId"]!=native["inFlight"]||
        marker["tool"]!=native["inFlightTool"])return null
    val id=(marker["callId"] as? JsonPrimitive)?.takeIf {it.isString}?.content ?: return null
    val tool=(marker["tool"] as? JsonPrimitive)?.takeIf {it.isString}?.content ?: return null
    val events=native["events"] as? JsonArray ?: return null
    val last=(events.lastOrNull() as? JsonObject)?.get("kind") as? JsonObject ?: return null
    return (id to tool).takeIf {last["type"]==JsonPrimitive("tool_started")&&
        last["effect_id"]==JsonPrimitive(id)&&last["tool"]==JsonPrimitive(tool)}
}

internal const val GOAL_JOURNAL_REFUSED="공통 실행 기록이 재실행·만료·미확인 상태를 감지해 도구를 시작하지 않았습니다."

/** Host dispatch journal surface. Production is RustExecutionJournal; a double exists only in test sources. */
internal interface GoalExecutionJournal:AutoCloseable {
    fun begin(binding:String,call:ToolCall)
    fun outcome(call:ToolCall,result:ToolResult)
    fun checkpoint():String
    fun sealCheckpoint():String
}

internal fun goalJournalScopeId(request:QueuedChatRequest,scopeKey:String):String=ExternalAgentContract.sha(listOf(request.runId,request.threadId,
    request.branchId,request.projectId.orEmpty(),scopeKey,request.workspaceBinding.orEmpty()).joinToString("\n"))

/** The exact binding goalNativeEffectsUnresolved expects. A local-only run carries an explicit null revision. */
internal fun goalJournalBinding(request:QueuedChatRequest,scopeKey:String):JsonObject=buildJsonObject {
    put("runId",request.runId);put("threadId",request.threadId);put("branchId",request.branchId);put("projectId",request.projectId)
    put("scopeId",goalJournalScopeId(request,scopeKey));put("authorizationRevision",request.externalAgentRevision)
}

/** Local goal segments: no cloud prerequisite, at most one segment's steps, the goal's fixed 30-minute ceiling. */
internal fun localGoalJournalProfile(request:QueuedChatRequest):String=buildJsonObject {
    put("profileId","local-goal");put("provider",if(request.modelId.startsWith("paired-pc-"))"local_pc" else "local_phone")
    put("modelId","host-selected");put("reasoning",JsonNull)
    put("maxToolCalls",minOf(WorkSegments.STEP_BUDGET,request.goalSegment?.let {goalToolRoom(it,0)}?:WorkSegments.STEP_BUDGET).coerceAtLeast(1))
    put("deadlineMs",GoalSegmentBinding.MAX_DURATION_MS);put("cloudAuthorized",false)
}.toString()

/**
 * Write-ahead effect record shared by the cloud and local goal paths. A begin is durable before the effect starts;
 * a process death after it restores an uncertain in-flight call. Never a permission or completion receipt.
 */
internal class GoalEffectRecorder(private val journal:GoalExecutionJournal,private val binding:suspend()->String,
    private val persist:suspend(String)->Unit):AutoCloseable {
    private var inFlight:ToolCall?=null
    /** False means the effect must not start; the caller records a no-effect failure. */
    suspend fun begin(call:ToolCall):Boolean {
        if(inFlight!=null)return false
        val bound=try{binding()}catch(cancel:CancellationException){throw cancel}catch(_:Exception){return false}
        if(runCatching{journal.begin(bound,call)}.isFailure)return false
        inFlight=call
        // SQLCipher commit is the write-ahead boundary. A process death after this point
        // restores an uncertain in-flight call and cannot silently replay a write.
        persist(journal.checkpoint())
        return true
    }
    /** Actual host executor result only; a missing finish leaves the call uncertain. */
    suspend fun finish(result:ToolResult) {
        val call=inFlight?:return
        if(result.id!=call.id)return // An inner tool result cannot resolve the enclosing call.
        withContext(NonCancellable){journal.outcome(call,result);inFlight=null;persist(journal.checkpoint())}
    }
    suspend fun run(call:ToolCall,refused:()->ToolResult,execute:suspend()->ToolResult):ToolResult {
        if(!begin(call))return refused()
        val result=execute()
        finish(result)
        return result
    }
    fun checkpoint():String=journal.checkpoint()
    fun sealCheckpoint():String=journal.sealCheckpoint()
    override fun close()=journal.close()
}
