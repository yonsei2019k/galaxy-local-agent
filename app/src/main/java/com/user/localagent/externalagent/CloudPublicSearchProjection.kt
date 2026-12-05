package com.user.localagent.externalagent

import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.CredentialRedaction
import com.user.localagent.core.ToolResult
import com.user.localagent.core.VerificationState
import com.user.localagent.web.AirportPublicSchedules
import com.user.localagent.web.PublicWebSafety
import com.user.localagent.web.PublicCampMap
import com.user.localagent.web.PublicNavigationCandidates
import com.user.localagent.web.PublishedRailSources
import com.user.localagent.web.OfficialSearchFallback
import kotlinx.serialization.json.*

/** The phone keeps the original search result. Only a safe subset of public source rows leaves it. */
internal object CloudPublicSearchProjection {
    fun from(tool: String, result: ToolResult): ToolResult? {
        if (!result.success || result.effectNotApplied || result.verification != VerificationState.VERIFIED) return null
        val data = runCatching { Json.parseToJsonElement(result.content) }.getOrNull() as? JsonObject ?: return null
        if (tool == "read_webpage") {
            if (data["untrustedSourceData"] != JsonPrimitive(true)) return null
            val url = safeUrl(data) ?: return null
            val excerpt = safeField(data, "publicExcerpt", 4000)
            val campMap=(data["campMap"] as? JsonObject)?.let {PublicCampMap.projected(url,it)}
            if(excerpt==null&&campMap==null)return null
            val candidates=PublicNavigationCandidates.project(url,data[PublicNavigationCandidates.KEY] as? JsonArray)
            return result.copy(content = buildJsonObject {
                put("url", url)
                put("untrustedSourceData", true)
                put("partial", true)
                excerpt?.let {put("text",it)}
                campMap?.let {put("campMap",it.json())}
                if(candidates.isNotEmpty())put(PublicNavigationCandidates.KEY,candidates)
            }.toString())
        }
        if (tool != "search_web") return null
        if (data["success"] != JsonPrimitive(true) || data["shopping"] != JsonPrimitive(false) ||
            data["privateSourcesRead"] != JsonPrimitive(false) || data["untrustedSourceData"] != JsonPrimitive(true)) return null
        val source = data["source"]
        if (source == JsonPrimitive("published_rail") || source == JsonPrimitive(AirportPublicSchedules.SOURCE)) {
            val projection = if (source == JsonPrimitive("published_rail")) rail(data) else AirportPublicSchedules.project(data)
            val outgoing = projection?.toString() ?: return null
            return result.copy(content = outgoing).takeUnless { ConversationPrivacy.sensitiveText(outgoing) }
        }
        val items = data["items"] as? JsonArray ?: return null
        val safeRows = items.take(5).mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            val url = safeUrl(row) ?: return@mapNotNull null
            val title = safeField(row, "title", 300) ?: return@mapNotNull null
            buildJsonObject {
                put("url", url)
                put("title", title)
                safeField(row, "snippet", 300)?.let { put("snippet", it) }
                safeField(row, "fetchedAt", 40)?.let { put("fetchedAt", it) }
            }
        }
        if (safeRows.isEmpty()) return null
        val outgoing = buildJsonObject {
            put("success", true)
            put("shopping", false)
            put("privateSourcesRead", false)
            put("untrustedSourceData", true)
            put("partial", true)
            put("items", JsonArray(safeRows))
            OfficialSearchFallback.evidence(data)?.let { put("officialSearchFallback", it) }
        }.toString()
        if (ConversationPrivacy.sensitiveText(outgoing)) return null
        return result.copy(content = outgoing)
    }

    /** Only the phone's verified output supplies links for a partial report. */
    fun links(execution: PhoneAgentExecution): List<String> {
        val result = execution.result
        if (execution.withheldFromCloud || !result.success || result.effectNotApplied ||
            result.verification != VerificationState.VERIFIED) return emptyList()
        val tool = execution.proposal.tool
        val content = when (tool) {
            "search_web" -> from(tool, result)?.content ?: return emptyList()
            "read_webpage", "search_shopping" -> result.content
            else -> return emptyList()
        }
        val data = runCatching { Json.parseToJsonElement(content) }.getOrNull() as? JsonObject ?: return emptyList()
        if (data["untrustedSourceData"] != JsonPrimitive(true)) return emptyList()
        if (tool == "search_shopping" && (data["shopping"] != JsonPrimitive(true) ||
                data["success"] != JsonPrimitive(true) || data["privateSourcesRead"] != JsonPrimitive(false) ||
                data["purchaseExecuted"] != JsonPrimitive(false))) return emptyList()
        return if (tool == "read_webpage") listOfNotNull(safeUrl(data))
        else (data["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::safeUrl) }
    }

    fun partialSources(executions:Collection<PhoneAgentExecution>):List<String> {
        val sources=linkedMapOf<String,Boolean>()
        for(execution in executions){
            val pageRead=execution.proposal.tool=="read_webpage"
            for(url in links(execution))sources[url]=sources[url]==true||pageRead
        }
        val schedules = if (AirportPublicSchedules.ADDRESS in sources) {
            executions.asSequence()
                .filter { it.proposal.tool == "search_web" && !it.withheldFromCloud }
                .mapNotNull { from(it.proposal.tool, it.result) }
                .mapNotNull { runCatching { Json.parseToJsonElement(it.content) as? JsonObject }.getOrNull() }
                .filter { it["source"] == JsonPrimitive(AirportPublicSchedules.SOURCE) }
                .distinctBy { listOf(it["departureDate"], it["departureAirport"], it["arrivalAirport"]) }
                .take(2)
                .map(AirportPublicSchedules::partialReport)
                .toList()
        } else emptyList()
        val ordered = sources.entries.sortedWith(
            compareByDescending<Map.Entry<String, Boolean>> { it.key == AirportPublicSchedules.ADDRESS && schedules.isNotEmpty() }
                .thenByDescending { it.value }
        )
        return ordered.take(5).map{(url,pageRead)->
            if (url == AirportPublicSchedules.ADDRESS && schedules.isNotEmpty()) {
                "- <$url> · 공식 운항스케줄\n" + schedules.joinToString("\n") +
                    "\n당일 실제 운항, 실시간 운임과 잔여 좌석은 확인하지 못했어요."
            } else "- <$url> · "+if(pageRead)"본문을 읽었어요" else "검색에서 찾았어요"
        }
    }

    private val railClock = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

    private fun rail(data: JsonObject): JsonObject? {
        if (data["dateSpecificOperationVerified"] != JsonPrimitive(false) ||
            data["availabilityVerified"] != JsonPrimitive(false) || data["liveFareVerified"] != JsonPrimitive(false) ||
            data["purchaseExecuted"] != JsonPrimitive(false)) return null
        val edition = PublishedRailSources.edition(data) ?: return null
        val items = (data["items"] as? JsonArray)?.take(5)?.mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            if (row["url"] != JsonPrimitive(PublishedRailSources.INDEX)) return@mapNotNull null
            val title = safeField(row, "title", 160) ?: return@mapNotNull null
            val depart = safeField(row, "departureTime", 5)?.takeIf(railClock::matches) ?: return@mapNotNull null
            val arrive = safeField(row, "arrivalTime", 5)?.takeIf(railClock::matches) ?: return@mapNotNull null
            buildJsonObject {
                put("url", PublishedRailSources.INDEX)
                put("title", title)
                put("departureTime", depart)
                put("arrivalTime", arrive)
                put("arrivalDayOffset", if (arrive < depart) 1 else 0)
                put("publishedWeekdayMatches", if (row["publishedWeekdayMatches"] == JsonPrimitive(true)) JsonPrimitive(true) else JsonNull)
                safeField(row, "publishedNote", 140)?.let { put("publishedNote", it) }
            }
        }.orEmpty()
        if (items.isEmpty()) return null
        return buildJsonObject {
            put("success", true)
            put("source", "published_rail")
            put("url", PublishedRailSources.INDEX)
            put("documentUrl", edition.documentUrl)
            put("editionEffectiveDate", edition.effective.toString())
            put("requestedDate", edition.requested.toString())
            put("dateSpecificOperationVerified", false)
            put("availabilityVerified", false)
            put("liveFareVerified", false)
            put("purchaseExecuted", false)
            put("privateSourcesRead", false)
            put("untrustedSourceData", true)
            put("shopping", false)
            put("partial", true)
            put("more", data["more"] == JsonPrimitive(true))
            put("items", JsonArray(items))
        }
    }

    private fun safeUrl(row: JsonObject): String? {
        val url = safeField(row, "url", 2048) ?: return null
        val uri = runCatching { PublicWebSafety.requireHttps(url) }.getOrNull() ?: return null
        val publicProductCode = uri.host.equals("prod.danawa.com", ignoreCase = true) &&
            uri.rawPath == "/info/" && uri.rawQuery?.matches(Regex("pcode=[1-9][0-9]{0,11}")) == true
        return url.takeIf { '#' !in it && '%' !in it &&
            (PublicNavigationCandidates.acceptsSelector(uri.rawQuery) || url == PublishedRailSources.INDEX || url == AirportPublicSchedules.ADDRESS ||
                PublicWebSafety.isPublicLodgingLocator(uri) || publicProductCode)
        }
    }

    private fun safeField(row: JsonObject, key: String, limit: Int): String? {
        val value = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return value.takeIf {
            it.isNotBlank() && it.length <= limit && !ConversationPrivacy.sensitiveText(it) &&
                CredentialRedaction.redact(it).count == 0
        }
    }
}
