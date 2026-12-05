package com.user.localagent

import com.user.localagent.core.ObservedToolOutcome
import com.user.localagent.core.VerificationState
import com.user.localagent.web.PublicWebSafety
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.*

/** Only whitelisted display fields from a verified response. Never copies arbitrary tool payloads. */
internal object ObservedResultCards {
    const val KEY = "hostResultCardsV1"
    private const val MAX_ROWS = 12
    private const val MAX_CARD_CHARS = 16_000
    private val kinds = setOf(
        "calendar", "free_time", "contacts", "clock", "web", "shopping", "youtube", "reminders", "note", "storage",
    )

    fun collect(outcomes: List<ObservedToolOutcome>, includeClock: Boolean = false): JsonArray {
        var chars = 0
        val cards = outcomes.asReversed().asSequence()
            .filter { includeClock || it.call.name != "get_current_datetime" }
            .mapNotNull(::project).distinctBy { it["kind"] }
            .filter { card ->
                val size = card.toString().length
                (chars + size <= MAX_CARD_CHARS).also { fits -> if (fits) chars += size }
            }.take(6).toList()
        return JsonArray(cards.asReversed())
    }

    fun read(context: JsonObject, includeClock: Boolean = true): JsonArray? =
        (context[KEY] as? JsonArray)?.takeIf { cards ->
            cards.size in 1..6 && cards.all { card ->
                card is JsonObject && card.string("kind") in kinds &&
                    ((card["rows"] as? JsonArray)?.size ?: 0) in 1..MAX_ROWS
            }
        }?.let { cards ->
            if (includeClock) cards else JsonArray(cards.filter { it.jsonObject.string("kind") != "clock" })
        }?.takeIf { it.isNotEmpty() }

    private fun project(observed: ObservedToolOutcome): JsonObject? {
        val (call, result) = observed
        if (!result.success || result.verification != VerificationState.VERIFIED || result.content.length > 65_536)
            return null
        val body = result.content
        return runCatching {
            when (call.name) {
                "get_current_datetime" -> {
                    val date = ZonedDateTime.parse(body)
                    card("clock", listOf(row(date.withNano(0).format(DateTimeFormatter.ISO_LOCAL_TIME),
                        date.toLocalDate().toString() + " · " + date.zone.id)))
                }
                "search_contacts" -> contacts(body)
                "list_calendar_events" -> phoneCalendar(body)
                "list_google_calendar_events" -> connectionCalendar(body.json())
                "find_free_time" -> freeTime(body.json())
                "search_web", "search_shopping" -> search(body.json(), call.name == "search_shopping")
                "read_webpage" -> publicPage(body.json())
                "search_youtube_videos" -> youtube(body.json())
                "list_reminders" -> reminders(body.json())
                "read_note" -> note(body.json())
                "inspect_project_storage" -> storage(body.json())
                else -> null
            }
        }.getOrNull()
    }

    private fun contacts(body: String): JsonObject? {
        val rows = body.lineSequence().mapNotNull { line ->
            val index = line.lastIndexOf(" | ")
            if (index <= 0) return@mapNotNull null
            val number = line.substring(index + 3)
            if (!number.matches(Regex("[+0-9 ()-]{5,35}"))) return@mapNotNull null
            val digits = number.filter(Char::isDigit)
            if (digits.length < 5) return@mapNotNull null
            row(line.substring(0, index), "번호 끝 " + digits.takeLast(4))
        }.take(MAX_ROWS + 1).toList()
        return card("contacts", rows)
    }

    private fun phoneCalendar(body: String): JsonObject? {
        val rows = body.lineSequence().mapNotNull { line ->
            val end = line.lastIndexOf(" | ")
            val start = line.lastIndexOf(" | ", end - 1)
            if (start <= 0) return@mapNotNull null
            val from = ZonedDateTime.parse(line.substring(start + 3, end))
            val to = ZonedDateTime.parse(line.substring(end + 3))
            row(line.substring(0, start), range(from.toOffsetDateTime().toString(), to.toOffsetDateTime().toString()),
                group = from.toLocalDate().toString())
        }.take(MAX_ROWS + 1).toList()
        return card("calendar", rows, body.count { it == '\n' } >= 49)
    }

    private fun connectionCalendar(body: JsonObject): JsonObject? {
        if (body["sourceRevalidated"] != JsonPrimitive(true) || body["service"] != JsonPrimitive("calendar")) return null
        val data = body["data"] as? JsonObject ?: return null
        return card("calendar", data.rows("items") { item ->
            val start = item["start"] as? JsonObject ?: return@rows null
            val end = item["end"] as? JsonObject ?: return@rows null
            val from = start.string("dateTime") ?: start.string("date") ?: return@rows null
            val to = end.string("dateTime") ?: end.string("date") ?: return@rows null
            val title = item.string("summary") ?: return@rows null
            row(title, range(from, to), group = from.take(10))
        }, body.flag("hasMore") || body.flag("truncated") || data.string("nextPageToken") != null)
    }

    private fun freeTime(body: JsonObject): JsonObject? {
        if (body.string("source") != "caller_supplied_intervals_only") return null
        return card("free_time", body.rows("windows") { item ->
            val from = item.string("start") ?: return@rows null
            val to = item.string("end") ?: return@rows null
            row(range(from, to), group = from.take(10))
        }, body.flag("hasMore"))
    }

    private fun search(body: JsonObject, shopping: Boolean): JsonObject? {
        if (!body.flag("success") || body["privateSourcesRead"] != JsonPrimitive(false)) return null
        val publishedRail = body["source"] == JsonPrimitive("published_rail")
        return card(if (shopping) "shopping" else "web", body.rows("items") { item ->
            val title = item.string("title") ?: return@rows null
            val link = publicLink(item.string("url")) ?: return@rows null
            val detail = if (shopping) {
                val price = (item["price"] as? JsonPrimitive)?.contentOrNull
                val currency = item.string("currency")
                val amount = if (price != null && currency != null) "$price $currency" else null
                listOfNotNull(amount, item.string("merchant"), link.host).joinToString(" · ")
            } else if (publishedRail) {
                val departure = item.string("departureTime") ?: return@rows null
                val arrival = item.string("arrivalTime") ?: return@rows null
                val arrivalDay = if (item["arrivalDayOffset"] == JsonPrimitive(1)) "다음 날 " else ""
                "$departure 출발 · $arrivalDay$arrival 도착 · 게시 시간표"
            } else link.host
            row(title, detail, item.string("snippet"), link = link.toASCIIString())
        }, publishedRail || body.flag("partial"))
    }

    private fun publicPage(body: JsonObject): JsonObject? {
        val link = publicLink(body.string("url")) ?: return null
        val title = body.string("title") ?: link.host
        return card("web", listOf(row(title, link.host, body.string("publicExcerpt") ?: body.string("text"),
            link = link.toASCIIString())), body.flag("truncated"))
    }

    private fun youtube(body: JsonObject): JsonObject? {
        if (!body.flag("sourceRevalidated") || body.string("service") != "youtube") return null
        val data = body["data"] as? JsonObject ?: return null
        return card("youtube", data.rows("items") { item ->
            val snippet = item["snippet"] as? JsonObject ?: return@rows null
            val title = snippet.string("title") ?: return@rows null
            val id = (item["id"] as? JsonObject)?.string("videoId")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }
            row(title, snippet.string("channelTitle"), link = id?.let { "https://www.youtube.com/watch?v=$it" })
        }, body.flag("hasMore") || body.flag("truncated") || data.string("nextPageToken") != null)
    }

    private fun reminders(body: JsonObject): JsonObject? {
        if (body.string("source") != "current_request_reminders" || body.string("status") != "ok") return null
        return card("reminders", body.rows("reminders") { item ->
            row(item.string("title") ?: return@rows null, item.string("datetime"))
        }, body.flag("truncated"))
    }

    private fun note(body: JsonObject): JsonObject? {
        val text = body.string("text") ?: return null
        return card("note", listOf(row(body.string("title") ?: "메모", excerpt = text)),
            text.length > 1200 || body.flag("partial") || body.flag("hasMore") || !body.flag("completeBody"))
    }

    private fun storage(body: JsonObject): JsonObject? {
        if (body.string("scope") != "selected_project_only" || body.string("status") != "ok" ||
            !body.flag("readOnly") || body["filesChanged"] != JsonPrimitive(false)) return null
        val count = (body["observedFiles"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: return null
        val bytes = (body["observedKnownBytes"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
        val rows = listOf(row("확인한 파일", "${count}개")) +
            listOfNotNull(bytes?.let { row("확인한 크기", "${it}바이트") })
        return card("storage", rows, body.flag("partial") || !body.flag("enumerationComplete") || body.flag("sizeTotalCapped"))
    }

    private fun row(title: String, detail: String? = null, excerpt: String? = null, group: String? = null, link: String? = null) =
        buildJsonObject {
            put("title", clean(title, 240).ifBlank { "제목 없음" })
            detail?.let { clean(it, 240).takeIf(String::isNotBlank)?.let { value -> put("detail", value) } }
            excerpt?.let {
                it.replace(Regex("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]+"), " ").trim().take(1200)
                    .takeIf(String::isNotBlank)?.let { value -> put("excerpt", value) }
            }
            group?.let { clean(it, 40).takeIf(String::isNotBlank)?.let { value -> put("group", value) } }
            link?.let { put("link", it) }
        }

    private fun card(kind: String, rows: List<JsonObject>, partial: Boolean = false): JsonObject? =
        rows.takeIf { it.isNotEmpty() }?.let {
            buildJsonObject {
                put("kind", kind)
                put("rows", JsonArray(rows.take(MAX_ROWS)))
                if (partial || rows.size > MAX_ROWS) put("partial", true)
            }
        }

    private fun String.json() = Json.parseToJsonElement(this).jsonObject
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.flag(key: String) = get(key) == JsonPrimitive(true)
    private fun JsonObject.rows(key: String, project: (JsonObject) -> JsonObject?): List<JsonObject> =
        (get(key) as? JsonArray).orEmpty().asSequence().mapNotNull { it as? JsonObject }
            .mapNotNull(project).take(MAX_ROWS + 1).toList()
    private fun range(from: String, to: String) = "$from ~ $to"
    private fun clean(value: String, max: Int) = value.replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ").trim().take(max)
    private fun publicLink(value: String?): URI? = value?.takeIf { it.length <= 2048 }?.let {
        runCatching { PublicWebSafety.requireHttps(it) }.getOrNull()?.takeIf { url ->
            url.scheme == "https" && !url.host.equals("appassets.androidplatform.net", ignoreCase = true) &&
                url.toASCIIString().length <= 2048 && '@' !in url.toASCIIString()
        }
    }
}
