package com.user.localagent.web

import android.content.Context
import com.user.localagent.compute.PcTransport
import com.user.localagent.core.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

internal object OfficialSearchFallback {
    private val subjects = mapOf(
        "kopis" to "공연 일정",
        "tago_flights" to "국내선 운항 일정",
        "seoul_reservations" to "site:yeyak.seoul.go.kr 서울시 공공서비스예약",
        "published_rail" to "site:www.srail.or.kr 열차운임 시간표",
    )

    fun query(call: ToolCall): ToolCall? {
        if (call.name != "search_web") return null
        val subject = subjects[call.arguments["source"]?.jsonPrimitive?.content] ?: return null
        val query = buildList {
            add(call.arguments.getValue("query").jsonPrimitive.content)
            add(subject)
            for (key in listOf("startDate", "endDate", "startTime")) {
                call.arguments[key]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)?.let(::add)
            }
        }.joinToString(" ")
        return call.copy(arguments = buildJsonObject { put("query", query) })
    }

    fun annotate(call: ToolCall, result: JsonObject): JsonObject {
        val evidence = checkNotNull(evidence(call.arguments["source"]?.jsonPrimitive?.content))
        return JsonObject(result + mapOf("officialSearchFallback" to evidence, "partial" to JsonPrimitive(true)))
    }

    private fun evidence(source: String?): JsonObject? {
        if (source !in subjects.keys) return null
        return buildJsonObject {
            put("requestedSource", source)
            put("requestedSourceVerified", false)
            put("kind", "PUBLIC_WEB_LEADS")
        }
    }

    fun evidence(result: JsonObject): JsonObject? {
        val fallback = result["officialSearchFallback"] as? JsonObject ?: return null
        val source = (fallback["requestedSource"] as? JsonPrimitive)?.contentOrNull
        return evidence(source)?.takeIf { it == fallback }
    }
}

/** Only bound by the cloud run coordinator after it captures the public search tool grant. */
internal class PairedPublicSearch(
    private val context: Context,
    private val allowed: suspend (String) -> Boolean,
) {
    suspend fun read(call: ToolCall): JsonObject? {
        val store = call.arguments["store"]?.jsonPrimitive?.content
        val source = call.arguments["source"]?.jsonPrimitive?.content
        val kind = when {
            call.name == "search_web" && source in setOf("kopis", "tago_flights", "seoul_reservations", "published_rail") -> requireNotNull(source)
            call.name == "search_web" && call.arguments["source"]?.jsonPrimitive?.content == "naver_places" -> "local"
            call.name == "search_shopping" && (store == null || store == "naver") -> "shop"
            else -> return null
        }
        if (!allowed(call.name)) return null
        val transport = PcTransport(context)
        val config = try {
            transport.available()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        } ?: return null
        val endpoint = if (kind in setOf("local", "shop")) "naver" else kind
        val healthKey = when (endpoint) {
            "kopis" -> "kopisPublicSearch"
            "tago_flights" -> "tagoPublicSearch"
            "seoul_reservations" -> "seoulReservationSearch"
            "published_rail" -> "publishedRailSearch"
            else -> "naverPublicSearch"
        }
        val health = transport.lastHealth
        val airportSchedule = endpoint == "tago_flights" && health?.get("airportPublicSchedule") == JsonPrimitive(true)
        if (health?.get(healthKey) != JsonPrimitive(true) && !airportSchedule) return null
        check(allowed(call.name)) { "검색 연결 권한이 변경됐어요." }
        val body = buildJsonObject {
            if (endpoint != "naver") {
                for (key in listOf("startDate", "endDate", "startTime", "page")) call.arguments[key]?.let { put(key, it) }
            } else put("kind", kind)
            put("query", call.arguments.getValue("query"))
        }
        val result = try {
            val path = "/v1/public-search/${endpoint.replace('_', '-')}"
            val timeoutMs = if (endpoint in setOf("published_rail", "tago_flights")) 16_000 else 6500
            transport.json(config, path, "POST", body, timeoutMs)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        check(allowed(call.name)) { "검색 연결 권한이 변경됐어요." }
        if (endpoint == "published_rail") {
            PublishedRailSources.unsupported(result, call.arguments.getValue("startDate").jsonPrimitive.content)?.let { return it }
        }
        return result.takeIf { it["success"] == JsonPrimitive(true) && it["items"] is JsonArray &&
            it.getValue("items").jsonArray.size in 1..5 }
    }

    companion object {
        fun combinedShopping(naver: JsonObject, other: JsonObject): JsonObject {
            val prior = (other["items"] as? JsonArray).orEmpty()
            val listed = naver.getValue("items").jsonArray
            val priorByUrl = prior.filterIsInstance<JsonObject>().associateBy { it["url"] }
            val listingRows = listed.map { row ->
                val listing = row.jsonObject
                val details = priorByUrl[listing["url"]]
                // A matching search hit cannot displace stronger observations from the actual product page.
                if (details == null) listing else JsonObject(details + ("naverListing" to listing))
            }
            val mixed = (listingRows.take(2) + prior + listingRows.drop(2))
                .distinctBy { it.jsonObject["url"] }.take(5)
            return JsonObject(other + mapOf("success" to JsonPrimitive(true), "items" to JsonArray(mixed),
                "partial" to JsonPrimitive(other["partial"] == JsonPrimitive(true) ||
                    other["success"] != JsonPrimitive(true) || (listed + prior).distinctBy { it.jsonObject["url"] }.size > mixed.size)))
        }
    }
}
