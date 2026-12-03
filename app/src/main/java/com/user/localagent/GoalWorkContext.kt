package com.user.localagent

import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.*

/** Bounded observations for replanning. Source data cannot grant tools or satisfy completion checks. */
internal object GoalWorkContext {
    private const val LIMIT=16
    private const val EXCERPT=800
    private val reads=setOf("search_web","search_shopping","read_webpage","read_web_page","read_public_pdf","read_project_file","search_notes",
        "read_note","list_calendar_events","read_pc_browser_page","read_app_browser_page")

    fun capture(prior:JsonArray,source:String,observed:ObservedToolOutcome?):JsonArray {
        val call=observed?.call?:return prior
        val result=observed.result
        if(call.name !in reads||call.id.length !in 1..128||source.length !in 1..128||
            result.id!=call.id||!result.success||result.effectNotApplied||
            result.verification!=VerificationState.VERIFIED||result.content.isBlank())return prior
        if(ConversationPrivacy.matchKind(result.content)==ConversationPrivacy.MatchKind.CREDENTIAL)return prior
        val excerpt=result.content.take(EXCERPT).let {if(it.lastOrNull()?.isHighSurrogate()==true)it.dropLast(1) else it}
        val key=goalDigest(call.name+":"+goalCanonical(call.arguments))
        val entry=buildJsonObject {
            put("sourceRunId",source);put("callId",call.id);put("key",key);put("tool",call.name)
            put("excerpt",excerpt);put("partial",excerpt.length<result.content.length)
        }
        return JsonArray((prior.filterNot {it.jsonObject["key"]==JsonPrimitive(key)}+entry).takeLast(LIMIT))
    }

    fun parse(element:JsonElement):JsonArray {
        val observations=element.jsonArray
        require(observations.size<=LIMIT)
        observations.forEach {
            val row=it.jsonObject
            require(row.keys==setOf("sourceRunId","callId","tool","key","excerpt","partial"))
            fun string(key:String)=row.getValue(key).jsonPrimitive.let {v->require(v.isString);v.content}
            require(string("sourceRunId").length in 1..128&&string("callId").length in 1..128&&
                string("tool") in reads&&string("key").matches(Regex("[a-f0-9]{64}"))&&
                string("excerpt").length in 1..EXCERPT)
            require(row.getValue("partial").jsonPrimitive.let {v->!v.isString&&v.booleanOrNull!=null})
        }
        return observations
    }

    fun forPrompt(observations:JsonArray,maxChars:Int):JsonArray {
        val selected=mutableListOf<JsonElement>()
        for(entry in observations.asReversed()) {
            if(JsonArray(selected+entry).toString().length>maxChars)continue
            selected+=entry
        }
        return JsonArray(selected.asReversed())
    }
}
