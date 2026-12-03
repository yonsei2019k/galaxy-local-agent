package com.user.localagent

import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GoalWorkContextTest {
    private val empty=JsonArray(emptyList())
    private fun observation(index:Int,body:String,verified:Boolean=true,tool:String="read_note"):ObservedToolOutcome {
        val call=ToolCall("call-$index",tool,buildJsonObject {put("id","note-$index")})
        return ObservedToolOutcome(call,ToolResult(call.id,verified,body,
            if(verified)VerificationState.VERIFIED else VerificationState.FAILED,"synthetic"))
    }

    @Test fun retainsVerifiedExcerptsAndSourceWithoutSplittingSurrogatePairs() {
        val body="가".repeat(799)+"😀 이후 문장"
        val saved=GoalWorkContext.capture(empty,"run",observation(1,body))
        val item=saved.single().jsonObject
        assertEquals("가".repeat(799),item.getValue("excerpt").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true),item["partial"])
        assertEquals(JsonPrimitive("run"),item["sourceRunId"])
        assertEquals(saved,GoalWorkContext.parse(Json.parseToJsonElement(saved.toString())))
        assertSame(saved,GoalWorkContext.capture(saved,"run",observation(2,"discard",verified=false)))
        assertSame(saved,GoalWorkContext.capture(saved,"run",observation(2,"discard",tool="send_gmail_message")))
        assertSame(saved,GoalWorkContext.capture(saved,"run",observation(2,"password: synthetic-placeholder")))
    }

    @Test fun repeatedQueryReplacesEvidenceAndPromptLimitCountsSerializedCharacters() {
        var saved=empty
        for(i in 0..21)saved=GoalWorkContext.capture(saved,"run",observation(i,"old"))
        saved=GoalWorkContext.capture(saved,"successor",observation(21,"\n\"최신\""))
        assertEquals(16,saved.size)
        val prompt=GoalWorkContext.forPrompt(saved,250)
        assertTrue(prompt.toString().length<=250)
        assertEquals(JsonPrimitive("successor"),prompt.last().jsonObject["sourceRunId"])
        assertEquals(JsonPrimitive("\n\"최신\""),prompt.last().jsonObject["excerpt"])
    }

    @Test fun verifiedPublicPageAndShoppingEvidenceSurviveASecondSourceFailure() {
        val page=GoalWorkContext.capture(empty,"run",observation(1,"Checked manufacturer document",tool="read_webpage"))
        val comparison=GoalWorkContext.capture(page,"run",observation(2,"Observed list price only",tool="search_shopping"))
        val afterFailure=GoalWorkContext.capture(comparison,"run",observation(3,"HTTP_STATUS_403",
            verified=false,tool="read_webpage"))
        assertSame(comparison,afterFailure)
        val restored=GoalWorkContext.parse(Json.parseToJsonElement(afterFailure.toString()))
        val prompt=GoalWorkContext.forPrompt(restored,1050)
        assertEquals(listOf("read_webpage","search_shopping"),prompt.map {it.jsonObject.getValue("tool").jsonPrimitive.content})
        assertEquals(listOf("Checked manufacturer document","Observed list price only"),
            prompt.map {it.jsonObject.getValue("excerpt").jsonPrimitive.content})
    }
}
