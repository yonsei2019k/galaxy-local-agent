package com.user.localagent

import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.WebAgentPolicy
import kotlinx.serialization.json.*
import java.net.URI
import java.text.BreakIterator
import java.util.Locale

/** Only sentences actually delivered by a public page read may prove that page's citation. */
internal object GoalPublicQuoteWitness {
    fun origin(url:String):String?=runCatching {
        require(WebAgentPolicy.urlAllowed(url) && !ConversationPrivacy.sensitiveText(url))
        val uri=URI(url)
        require(uri.scheme=="https" && uri.host!=null && uri.port in setOf(-1,443) &&
            uri.rawUserInfo==null && uri.rawQuery==null)
        "https://"+uri.host.lowercase(Locale.ROOT)
    }.getOrNull()

    fun matchesObservedAddress(url:String,payload:JsonObject):Boolean =
        payload["url"]==JsonPrimitive(url) || url.contains('#') &&
            payload["url"]==JsonPrimitive(url.substringBefore('#')) &&
            payload["selectedSectionAddress"]==JsonPrimitive(url)

    fun capture(input:ObservedToolOutcome):JsonObject? {
        val (call,result)=input
        val url=call.arguments["url"]?.jsonPrimitive?.content?:return null
        if(origin(url)==null)return null
        val payload=runCatching {Json.parseToJsonElement(result.content).jsonObject}.getOrNull()?:return null
        if(!matchesObservedAddress(url,payload) || payload["untrustedSourceData"]!=JsonPrimitive(true))return null
        val body=(payload["text"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
        if(body.length !in 16..4000 || ConversationPrivacy.matchKind(body)==ConversationPrivacy.MatchKind.CREDENTIAL)return null
        val progress=observedGoalProgress(call,result)?:return null
        val sentences=mutableSetOf<String>()
        val cuts=BreakIterator.getSentenceInstance(Locale.ROOT).apply {setText(body)}
        var start=cuts.first()
        var end=cuts.next()
        while(end!=BreakIterator.DONE) {
            val sentence=body.substring(start,end).trim()
            if((end<body.length || payload["truncated"]==JsonPrimitive(false)) &&
                sentence.lastOrNull() in setOf('.','!','?','。','！','？') &&
                GoalProjectQuoteWitness.isEligibleLine(sentence) && sentence.split(Regex("\\s+")).size<=25)
                sentences+=goalDigest(sentence)
            start=end
            end=cuts.next()
        }
        if(sentences.isEmpty())return null
        return buildJsonObject {
            put("readProgress",progress)
            put("lineDigests",JsonArray(sentences.map(::JsonPrimitive)))
        }
    }
}
