package com.user.localagent.web

import com.user.localagent.core.ToolCall
import com.user.localagent.core.VerificationState
import com.user.localagent.externalagent.CloudPublicSearchProjection
import com.user.localagent.tools.publicSearchToolResult
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedPublicSearchTest {
    @Test fun fallbackRetainsSearchConditionsAndDistinguishesLeadsFromOfficialRecords() {
        val call = ToolCall("flight-1", "search_web", buildJsonObject {
            put("query", "GMP-CJU")
            put("source", "tago_flights")
            put("startDate", "2026-12-12")
        })
        val fallback = checkNotNull(OfficialSearchFallback.query(call))
        assertEquals(setOf("query"), fallback.arguments.keys)
        assertTrue(fallback.arguments.getValue("query").jsonPrimitive.content.contains("GMP-CJU"))
        assertTrue(fallback.arguments.getValue("query").jsonPrimitive.content.contains("2026-12-12"))

        val response = OfficialSearchFallback.annotate(call, buildJsonObject {
            put("success", true); put("shopping", false); put("privateSourcesRead", false)
            put("untrustedSourceData", true)
            put("items", buildJsonArray { add(buildJsonObject {
                put("url", "https://airport.example.org/schedules")
                put("title", "공항 운항 안내")
            }) })
        })
        val evidence = response.getValue("officialSearchFallback").jsonObject
        assertEquals(JsonPrimitive("tago_flights"), evidence["requestedSource"])
        assertEquals(JsonPrimitive(true), response["partial"])
        val leads = publicSearchToolResult(call, response)
        assertTrue(leads.success)
        val projected = checkNotNull(CloudPublicSearchProjection.from(call.name, leads))
        val safe = Json.parseToJsonElement(projected.content).jsonObject
        assertEquals(evidence, safe["officialSearchFallback"])
        assertEquals(JsonPrimitive(false), evidence["requestedSourceVerified"])
        assertNull(safe["source"])

        val empty = JsonObject(response + ("success" to JsonPrimitive(false)) + ("items" to JsonArray(emptyList())))
        val missed = publicSearchToolResult(call, empty)
        assertFalse(missed.success)
        assertTrue(missed.effectNotApplied)
        assertEquals(VerificationState.FAILED, missed.verification)
        assertEquals(evidence, Json.parseToJsonElement(missed.content).jsonObject["officialSearchFallback"])
    }

    @Test fun matchingListingRetainsObservedMerchantPrice() {
        val url = "https://shop.example.org/sample"
        fun result(row: JsonObject) = buildJsonObject {
            put("items", JsonArray(listOf(row))); put("success", true)
        }
        val naver = result(buildJsonObject { put("url", url); put("listingPriceKrw", "9000"); put("price", JsonNull) })
        val merchant = result(buildJsonObject { put("url", url); put("price", "12000"); put("shipping", "3000") })
        val comparison = PairedPublicSearch.combinedShopping(naver, merchant)
        val row = comparison.getValue("items").jsonArray.single().jsonObject
        assertEquals("12000", row.getValue("price").jsonPrimitive.content)
        assertEquals("9000", row.getValue("naverListing").jsonObject.getValue("listingPriceKrw").jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), comparison["partial"])
    }
}
