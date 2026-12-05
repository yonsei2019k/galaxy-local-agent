package com.user.localagent.web

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PublishedRailSourcesTest {
    private val document = "https://www.srail.or.kr/cms/attach/download.do?pageId=TK0402050000&atchNo=24"
    private val response = """
        {"success":false,"code":"RAIL_EDITION_FORMAT_UNSUPPORTED","url":"${PublishedRailSources.INDEX}",
         "documentUrl":"$document","editionEffectiveDate":"2026-02-25","requestedDate":"2026-03-01",
         "documentFormat":"pdf","workerLocalDetails":"not for the caller"}
    """.trimIndent()

    @Test fun retainsTheExactPublicAttachmentWithoutVerifyingAnyRows() {
        val safe = checkNotNull(PublishedRailSources.unsupported(Json.parseToJsonElement(response).jsonObject, "2026-03-01"))
        assertEquals(JsonPrimitive(document), safe["documentUrl"])
        assertEquals(JsonPrimitive("pdf"), safe["documentFormat"])
        assertEquals(JsonPrimitive(false), safe["success"])
        assertEquals(JsonPrimitive(false), safe["timetableRowsVerified"])
        assertFalse("items" in safe)
        assertFalse("workerLocalDetails" in safe)
        val compound = JsonObject(Json.parseToJsonElement(response).jsonObject +
            ("documentFormat" to JsonPrimitive("ole")))
        assertEquals(JsonPrimitive("ole"), PublishedRailSources.unsupported(compound, "2026-03-01")?.get("documentFormat"))
    }

    @Test fun rejectsSubstitutedDocumentsAndAnEarlierRequestedDate() {
        val original = Json.parseToJsonElement(response).jsonObject
        assertNull(PublishedRailSources.unsupported(original, "2026-03-02"))
        for (changed in listOf(
            response.replace(document, "$document&session=private"),
            response.replace(document, document.replace("www.srail.or.kr", "www.srail.or.kr.evil.invalid")),
            response.replace("2026-02-25", "2026-03-02"),
            response.dropLast(1) + ""","items":[{"departureTime":"12:30"}]}""",
        )) assertNull(PublishedRailSources.unsupported(Json.parseToJsonElement(changed).jsonObject, "2026-03-01"))
        assertNotNull(PublishedRailSources.unsupported(JsonObject(original - "documentFormat"), "2026-03-01"))
    }
}
