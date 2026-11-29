package com.user.localagent

import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.ToolCall
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ObservedResultCardsTest {
    private fun result(name: String, text: String, proof: VerificationState = VerificationState.VERIFIED) =
        ObservedToolOutcome(ToolCall("id", name, JsonObject(emptyMap())), ToolResult("id", true, text, proof, "test"))

    @Test
    fun returnsOnlyVerifiedSupportedDataAndMasksContactNumbers() {
        val cards = ObservedResultCards.collect(listOf(
            result("search_contacts", "연락처 예시 | 010-1234-5678"),
            result("search_contacts", "다른 연락처 | 010-5555-1234", VerificationState.UNVERIFIED),
            result("list_messenger_notifications", "private notification"),
        ))
        assertEquals(listOf("contacts"), cards.map { it.jsonObject.getValue("kind").jsonPrimitive.content })
        val result = cards.toString()
        assertTrue(result.contains("5678"))
        assertFalse(result.contains("010-1234"))
        assertFalse(result.contains("5555"))
        assertFalse(result.contains("private notification"))
    }

    @Test
    fun planningClockStaysHiddenAndExplicitClockShowsWholeSeconds() {
        val observation = result("get_current_datetime", "2026-11-29T19:05:15.917916+09:00[Asia/Seoul]")
        assertTrue(ObservedResultCards.collect(listOf(observation)).isEmpty())

        val cards = ObservedResultCards.collect(listOf(observation), includeClock = true)
        val row = cards.single().jsonObject.getValue("rows").jsonArray.single().jsonObject
        assertEquals("19:05:15", row.getValue("title").jsonPrimitive.content)
        assertEquals("2026-11-29 · Asia/Seoul", row.getValue("detail").jsonPrimitive.content)

        val contacts = ObservedResultCards.collect(listOf(result("search_contacts", "예시 | 010-1234-5678")))
        val previous = buildJsonObject { put(ObservedResultCards.KEY, JsonArray(cards + contacts)) }
        assertEquals(contacts, ObservedResultCards.read(previous, includeClock = false))
        assertEquals(cards + contacts, ObservedResultCards.read(previous)?.toList())
    }

    @Test
    fun rejectsPrivateSearchAndUnsafeAddressesAndKeepsPublicPrice() {
        val public = """{"success":true,"privateSourcesRead":false,"partial":true,"items":[
            {"title":"샘플 상품","url":"https://example.com/item","price":"1500","currency":"KRW","image":"https://example.com/private"},
            {"title":"사설 주소","url":"https://127.0.0.1"},
            {"title":"사용자 정보","url":"https://name:password@example.com"}]}"""
        val cards = ObservedResultCards.collect(listOf(result("search_shopping", public),
            result("search_web", public.replace("privateSourcesRead\":false", "privateSourcesRead\":true"))))
        assertEquals(1, cards.size)
        val rows = cards.single().jsonObject.getValue("rows").jsonArray
        assertEquals(1, rows.size)
        assertTrue(rows.single().toString().contains("1500 KRW"))
        assertFalse(rows.single().toString().contains("private"))
    }
}
