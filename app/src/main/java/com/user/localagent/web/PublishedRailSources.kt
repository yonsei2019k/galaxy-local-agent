package com.user.localagent.web

import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Public file links that the paired worker observed in the official archive. */
internal object PublishedRailSources {
    const val INDEX = "https://www.srail.or.kr/cms/archive.do?pageId=TK0402050000"
    private val document = Regex("https://www\\.srail\\.or\\.kr/cms/attach/download\\.do\\?pageId=TK0402050000&atchNo=[0-9]{1,8}")

    data class Edition(val documentUrl: String, val effective: LocalDate, val requested: LocalDate)

    fun edition(result: JsonObject): Edition? {
        if (result["url"] != JsonPrimitive(INDEX)) return null
        val link = result.string("documentUrl")?.takeIf(document::matches) ?: return null
        val effective = result.day("editionEffectiveDate") ?: return null
        val requested = result.day("requestedDate") ?: return null
        if (effective > requested) return null
        return Edition(link, effective, requested)
    }

    fun unsupported(result: JsonObject, requestedDate: String): JsonObject? {
        if (result["success"] != JsonPrimitive(false) ||
            result["code"] != JsonPrimitive("RAIL_EDITION_FORMAT_UNSUPPORTED") ||
            result["items"]?.let { it !is JsonArray || it.isNotEmpty() } == true) return null
        val edition = edition(result)?.takeIf { it.requested.toString() == requestedDate } ?: return null
        return buildJsonObject {
            put("success", false)
            put("code", "RAIL_EDITION_FORMAT_UNSUPPORTED")
            put("url", INDEX)
            put("documentUrl", edition.documentUrl)
            put("requestedDate", edition.requested.toString())
            put("editionEffectiveDate", edition.effective.toString())
            result.string("documentFormat")?.takeIf { it == "pdf" || it == "ole" }?.let { put("documentFormat", it) }
            put("timetableRowsVerified", false)
            put("untrustedSourceData", true)
        }
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.day(key: String): LocalDate? =
        string(key)?.takeIf { it.length == 10 }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}
