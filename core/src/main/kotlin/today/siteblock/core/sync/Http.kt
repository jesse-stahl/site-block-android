package today.siteblock.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class HttpRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String)

/** [headers] use lower-case names (e.g. "date"). */
data class HttpResponse(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())

/** Blocking HTTP: HttpURLConnection in the app (on Dispatchers.IO), a fake in tests. Throws IOException when offline. */
fun interface HttpTransport {
    fun send(request: HttpRequest): HttpResponse
}

/** A refused or failed sync call. [status] is the HTTP status, 0 when there was none. Never carries a password. */
class SyncException(message: String, val status: Int = 0) : Exception(message)

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Firebase's `error.message` from a reply body, never the request. */
internal fun errorMessage(body: String): String =
    runCatching { ((Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject)?.str("message") }
        .getOrNull()?.take(200) ?: "no details"
