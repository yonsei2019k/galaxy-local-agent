package com.user.localagent.web

import java.time.LocalDate
import kotlinx.serialization.json.*

internal object AirportPublicSchedules {
    const val SOURCE = "airport_public_schedule"
    const val ADDRESS = "https://www.airport.co.kr/gimpo/cms/frCon/index.do?MENU_ID=1060&CONTENTS_NO=2"
    private val airport = Regex("[A-Z]{3}")
    private val flight = Regex("[A-Z0-9]{2}[0-9]{1,5}[A-Z]?")
    private val clock = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
    private val limits = listOf("dateSpecificOperationVerified", "availabilityVerified", "liveFareVerified", "purchaseExecuted")

    fun project(data: JsonObject): JsonObject? {
        if (limits.any { data[it] != JsonPrimitive(false) }) return null
        val day = data.date("departureDate") ?: return null
        val departure = data.string("departureAirport")?.takeIf(airport::matches) ?: return null
        val arrival = data.string("arrivalAirport")?.takeIf(airport::matches) ?: return null
        if (departure == arrival) return null
        val rows = (data["items"] as? JsonArray)?.take(5)?.mapNotNull {
            projectRow(it as? JsonObject ?: return@mapNotNull null, day, departure, arrival)
        }.orEmpty()
        if (rows.isEmpty()) return null
        return buildJsonObject {
            put("success", true)
            put("source", SOURCE)
            put("url", ADDRESS)
            put("departureDate", day.toString())
            put("departureAirport", departure)
            put("arrivalAirport", arrival)
            for (limit in limits) put(limit, false)
            put("shopping", false)
            put("privateSourcesRead", false)
            put("untrustedSourceData", true)
            put("partial", true)
            put("more", data["more"] == JsonPrimitive(true))
            put("items", JsonArray(rows))
        }
    }

    private fun projectRow(row: JsonObject, day: LocalDate, departure: String, arrival: String): JsonObject? {
        if (row["url"] != JsonPrimitive(ADDRESS) || row.string("departureAirport") != departure ||
            row.string("arrivalAirport") != arrival) return null
        val number = row.string("title")?.takeIf(flight::matches) ?: return null
        val start = row.string("departureTime")?.takeIf(clock::matches) ?: return null
        val end = row.string("arrivalTime")?.takeIf(clock::matches) ?: return null
        val first = row.date("publishedFrom") ?: return null
        val last = row.date("publishedThrough") ?: return null
        if (day < first || day > last) return null
        return buildJsonObject {
            put("url", ADDRESS)
            put("title", number)
            put("departureTime", start)
            put("arrivalTime", end)
            put("arrivalDayOffset", if (end < start) 1 else 0)
            put("publishedFrom", first.toString())
            put("publishedThrough", last.toString())
        }
    }

    fun partialReport(projected: JsonObject): String {
        val date = projected.getValue("departureDate").jsonPrimitive.content
        val departure = projected.getValue("departureAirport").jsonPrimitive.content
        val arrival = projected.getValue("arrivalAirport").jsonPrimitive.content
        val schedule = projected.getValue("items").jsonArray.take(3).joinToString("\n") { item ->
            val row = item.jsonObject
            val number = row.getValue("title").jsonPrimitive.content
            val start = row.getValue("departureTime").jsonPrimitive.content
            val end = row.getValue("arrivalTime").jsonPrimitive.content
            val arrivalLabel = if (row["arrivalDayOffset"] == JsonPrimitive(1)) "다음 날 $end 도착" else "$end 도착"
            "  - $number · $start 출발, $arrivalLabel"
        }
        return "  $date · $departure 출발 → $arrival 도착\n$schedule"
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.date(key: String): LocalDate? =
        string(key)?.takeIf { it.length == 10 }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}
