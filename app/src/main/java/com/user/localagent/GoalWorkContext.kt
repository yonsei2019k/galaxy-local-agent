package com.user.localagent

import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.*

/** Bounded observations for replanning. Project verification fingerprints stay out of model prompts. */
internal object GoalWorkContext {
    private const val LIMIT=16
    private const val EXCERPT=800
    private val reads=setOf("search_web","search_shopping","read_webpage","read_web_page","read_public_pdf","read_project_file","search_notes",
        "read_note","list_calendar_events","read_pc_browser_page","read_app_browser_page")

    fun capture(prior:JsonArray,source:String,observed:ObservedToolOutcome?,
        captureProjectQuote:Boolean=false,capturePublicQuote:Boolean=false):JsonArray {
        val call=observed?.call?:return prior
        val result=observed.result
        if(call.name !in reads||call.id.length !in 1..128||source.length !in 1..128||
            result.id!=call.id||!result.success||result.effectNotApplied||
            result.verification!=VerificationState.VERIFIED||result.content.isBlank())return prior
        if(ConversationPrivacy.matchKind(result.content)==ConversationPrivacy.MatchKind.CREDENTIAL)return prior
        val excerpt=result.content.take(EXCERPT).let {if(it.lastOrNull()?.isHighSurrogate()==true)it.dropLast(1) else it}
        val partial=excerpt.length<result.content.length
        val key=goalDigest(call.name+":"+goalCanonical(call.arguments))
        val entry=buildJsonObject {
            put("sourceRunId",source);put("callId",call.id);put("key",key);put("tool",call.name)
            put("excerpt",excerpt);put("partial",partial)
            if((partial || "offset" in call.arguments) && captureProjectQuote && call.name=="read_project_file") {
                GoalProjectQuoteWitness.capture(observed)?.let {put("projectQuote",it)}
            }
            if(capturePublicQuote && call.name=="read_webpage") {
                GoalPublicQuoteWitness.capture(observed)?.let {put("publicQuote",it)}
            }
        }
        return JsonArray((prior.filterNot {it.jsonObject["key"]==JsonPrimitive(key)}+entry).takeLast(LIMIT))
    }

    fun parse(element:JsonElement):JsonArray {
        val observations=element.jsonArray
        require(observations.size<=LIMIT)
        observations.forEach {
            val row=it.jsonObject
            val required=setOf("sourceRunId","callId","tool","key","excerpt","partial")
            require(row.keys.containsAll(required) && row.keys.all {it in required || it in setOf("projectQuote","publicQuote")})
            fun string(key:String)=row.getValue(key).jsonPrimitive.let {v->require(v.isString);v.content}
            require(string("sourceRunId").length in 1..128&&string("callId").length in 1..128&&
                string("tool") in reads&&string("key").matches(Regex("[a-f0-9]{64}"))&&
                string("excerpt").length in 1..EXCERPT)
            require(row.getValue("partial").jsonPrimitive.let {v->!v.isString&&v.booleanOrNull!=null})
            row["projectQuote"]?.let {proof->
                require(string("tool")=="read_project_file")
                GoalProjectQuoteWitness.validate(proof.jsonObject)
            }
            row["publicQuote"]?.let {proof->
                require(string("tool")=="read_webpage")
                GoalProjectQuoteWitness.validate(proof.jsonObject)
            }
        }
        return observations
    }

    fun forPrompt(observations:JsonArray,maxChars:Int):JsonArray {
        val selected=mutableListOf<JsonElement>()
        for(observation in observations.asReversed()) {
            val entry=JsonObject(observation.jsonObject-"projectQuote"-"publicQuote")
            if(JsonArray(selected+entry).toString().length>maxChars)continue
            selected+=entry
        }
        return JsonArray(selected.asReversed())
    }
}
