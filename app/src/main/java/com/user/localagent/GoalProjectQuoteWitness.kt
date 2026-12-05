package com.user.localagent

import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.workspace.ProjectTextPage
import kotlinx.serialization.json.*

/** Local-only fingerprints of complete lines delivered by the verified project file read. */
internal object GoalProjectQuoteWitness {
    private const val MAX_TEXT=8_000
    private const val MIN_LINE=16
    private const val MAX_LINE=400
    private val digestFormat=Regex("[a-f0-9]{64}")

    fun capture(observed:ObservedToolOutcome):JsonObject? {
        val (call,result)=observed
        val payload=runCatching {Json.parseToJsonElement(result.content).jsonObject}.getOrNull()?:return null
        val text=(payload["text"] as? JsonPrimitive)?.takeIf {it.isString}?.content?:return null
        if(text.length !in MIN_LINE..MAX_TEXT || payload["path"]!=call.arguments["path"] ||
            ConversationPrivacy.matchKind(text)==ConversationPrivacy.MatchKind.CREDENTIAL)return null
        val completeLines=if("offset" in call.arguments) {
            (ProjectTextPage.parse(payload,call)?:return null).wholeLines()
        } else {
            if(payload["truncated"]!=JsonPrimitive(false) || payload["sha256"]!=JsonPrimitive(goalDigest(text)))return null
            text.lineSequence()
        }
        val progress=observedGoalProgress(call,result)?:return null
        val lines=completeLines.map(String::trim).filter(::isEligibleLine).map(::goalDigest).toSet()
        if(lines.isEmpty())return null
        return buildJsonObject {
            put("readProgress",progress)
            put("lineDigests",JsonArray(lines.map(::JsonPrimitive)))
        }
    }

    fun validate(proof:JsonObject) {
        require(proof.keys==setOf("readProgress","lineDigests"))
        val read=proof.getValue("readProgress").jsonPrimitive
        require(read.isString && digestFormat.matches(read.content))
        val lines=proof.getValue("lineDigests").jsonArray
        require(lines.size in 1..MAX_TEXT/MIN_LINE && lines.toSet().size==lines.size)
        require(lines.all {it.jsonPrimitive.let {value->value.isString && digestFormat.matches(value.content)}})
    }

    fun matches(proof:JsonObject,readProgress:String?,reportedLineDigests:Set<JsonPrimitive>):Boolean =
        readProgress!=null && proof["readProgress"]==JsonPrimitive(readProgress) &&
            proof.getValue("lineDigests").jsonArray.any {it in reportedLineDigests}

    fun isEligibleLine(line:String):Boolean = line.length in MIN_LINE..MAX_LINE && line.any(Char::isLetterOrDigit)
}
