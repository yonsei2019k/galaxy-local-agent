package com.user.localagent

import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.ScheduledReadPolicy
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolRegistry
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import java.time.ZonedDateTime
import kotlinx.serialization.json.*

/** The result of the approved local clock call at execution time, independently of card rendering. */
internal object ScheduledClockObservation {
    const val KEY="hostScheduledClockV1"

    fun capture(request:QueuedChatRequest,actual:ObservedToolOutcome?):JsonObject? {
        if(!request.scheduledClockReceiptOnly || actual==null)return null
        val (call,result)=actual
        if(call.name!=ScheduledReadPolicy.CLOCK_TOOL || call.arguments.isNotEmpty() || call.id!=result.id ||
            !result.success || result.verification!=VerificationState.VERIFIED || !validValue(result.content))return null
        return buildJsonObject {put("occurrence",request.runId);put("call",call.id);put("value",result.content)}
    }

    fun restore(request:QueuedChatRequest,context:JsonObject):ObservedToolOutcome? {
        if(!request.scheduledClockReceiptOnly || request.previousSteps.none {
            it.tool==ScheduledReadPolicy.CLOCK_TOOL && it.arguments.isEmpty() && it.evidence.state==VerificationState.VERIFIED
        })return null
        val checkpoint=context[KEY] as? JsonObject ?: return null
        if(checkpoint["occurrence"]!=JsonPrimitive(request.runId))return null
        val id=(checkpoint["call"] as? JsonPrimitive)?.contentOrNull ?: return null
        val value=(checkpoint["value"] as? JsonPrimitive)?.contentOrNull ?: return null
        if(!validValue(value))return null
        val call=runCatching {ToolRegistry.validate(ToolCall(id,ScheduledReadPolicy.CLOCK_TOOL,buildJsonObject {}))}.getOrNull() ?: return null
        return ObservedToolOutcome(call,ToolResult(id,true,value,VerificationState.VERIFIED,request.previousSteps.last {it.tool==call.name}.evidence.summary))
    }

    private fun validValue(value:String)=value.length in 1..128 && runCatching {ZonedDateTime.parse(value)}.isSuccess
}
