package com.user.localagent.core.connections

import com.user.localagent.core.VerificationState
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.serialization.json.*

/** Reads the minimum Gmail metadata needed for a headline briefing. */
internal object GmailHeadlineRead {
    const val NAME = "list_gmail_headlines"
    const val TRANSIENT_FAILURE = "gmail_headline_temporarily_unavailable"
    const val LIMIT = 5
    private const val MESSAGES = "https://gmail.googleapis.com/gmail/v1/users/me/messages"
    private val quotaReasons = setOf("dailyLimitExceeded", "rateLimitExceeded", "userRateLimitExceeded")

    fun isTransient(error: IOException): Boolean =
        error is SocketTimeoutException || error is ConnectException || error is UnknownHostException

    fun searchUrl(query: String) = "$MESSAGES?maxResults=$LIMIT&q=${ConnectionRequests.encode(query)}"

    fun forbiddenByQuota(response: ApiResponse): Boolean {
        if (response.status != 403) return false
        val error = parse(response.body)?.get("error") as? JsonObject ?: return false
        val details = error["errors"] as? JsonArray ?: return false
        return details.any { (it as? JsonObject)?.get("reason").stringOrNull() in quotaReasons }
    }

    suspend fun read(first: ApiRequest, send: suspend (ApiRequest) -> ApiResponse,
        failure: (ApiResponse) -> ConnectionOutcome, now: () -> Long): ConnectionOutcome {
        val response = send(first)
        if (response.status !in 200..299) return failure(response)
        val page = parse(response.body) ?: return invalid("invalid_gmail_headline_page")
        if ("error" in page) return invalid("invalid_gmail_headline_page")
        val rows = page["messages"] as? JsonArray ?: if ("messages" !in page &&
            (page["resultSizeEstimate"] as? JsonPrimitive)?.intOrNull == 0) JsonArray(emptyList())
            else return invalid("invalid_gmail_headline_page")
        val nextPage = page["nextPageToken"]?.let { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return invalid("invalid_gmail_headline_page")
        }.orEmpty()
        if (rows.isEmpty() && nextPage.isNotBlank()) return invalid("invalid_gmail_headline_page")

        val titles = mutableListOf<JsonObject>()
        val ids = mutableSetOf<String>()
        var deferred: ConnectionOutcome? = null
        var transientFailure: ConnectionOutcome? = null
        for (row in rows.take(LIMIT)) {
            val id = (row as? JsonObject)?.get("id").stringOrNull() ?: continue
            if (!ids.add(id)) continue
            val key = runCatching { ConnectionRequests.key(id) }.getOrNull() ?: continue
            val item = try {
                send(ApiRequest("$MESSAGES/$key?format=metadata&metadataHeaders=Subject&metadataHeaders=From&metadataHeaders=Date"))
            } catch (error: IOException) {
                if (!isTransient(error)) throw error
                transientFailure = invalid(TRANSIENT_FAILURE)
                continue
            }
            val forbiddenByQuota = forbiddenByQuota(item)
            if (item.status == 401 || (item.status == 403 && !forbiddenByQuota)) return failure(item)
            if (forbiddenByQuota || item.status == 429 || item.hasRetryAfter) {
                deferred = failure(item)
                break
            }
            if (item.status in setOf(502, 503, 504)) transientFailure = failure(item)
            if (item.status in 200..299) parseHeadline(id, item.body)?.let(titles::add)
        }

        if (rows.isNotEmpty() && titles.isEmpty()) return deferred ?: transientFailure ?: invalid("gmail_headlines_unverified")
        val missed = rows.size - titles.size
        val result = buildJsonObject {
            put("service", "gmail")
            put("data", JsonArray(titles))
            put("untrustedSourceData", true)
            put("sourceRevalidated", true)
            put("completeDataset", false)
            put("hasMore", nextPage.isNotBlank() || rows.size > LIMIT)
            put("notRetrieved", missed)
            put("observedAt", now())
            deferred?.let { put("deferredReason", it.code) }
        }
        return ConnectionOutcome(true, VerificationState.VERIFIED, result.toString(),
            if (missed == 0) "gmail_headlines_observed" else "gmail_headlines_partial")
    }

    private fun parseHeadline(id: String, body: String): JsonObject? {
        val message = parse(body) ?: return null
        if (message["id"].stringOrNull() != id || "error" in message) return null
        val headers = ((message["payload"] as? JsonObject)?.get("headers") as? JsonArray) ?: return null
        return buildJsonObject {
            put("id", id)
            for ((name, field) in listOf("Subject" to "subject", "From" to "from", "Date" to "date")) {
                val value = headers.asSequence().filterIsInstance<JsonObject>()
                    .firstOrNull { it["name"].stringOrNull().equals(name, ignoreCase = true) }
                    ?.get("value").stringOrNull()
                value?.let { put(field, it.filterNot(Char::isISOControl).take(512)) }
            }
        }
    }

    private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun parse(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    private fun invalid(code: String) = ConnectionOutcome(false, VerificationState.FAILED, "{}", code)
}
