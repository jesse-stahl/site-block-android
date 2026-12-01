package today.siteblock.core.sync

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Records requests and answers from a queue of (status, body) replies. No reply left = offline. */
class FakeTransport(val replies: MutableList<Pair<Int, String>> = mutableListOf()) : HttpTransport {
    val requests = mutableListOf<HttpRequest>()

    override fun send(request: HttpRequest): HttpResponse {
        requests += request
        if (replies.isEmpty()) throw IOException("offline")
        val (status, body) = replies.removeAt(0)
        return HttpResponse(status, body)
    }

    fun json(index: Int): JsonObject = Json.parseToJsonElement(requests[index].body).jsonObject
}

class MemoryTokens(var token: String? = null) : TokenStore {
    override fun load(): String? = token
    override fun save(token: String?) { this.token = token }
}
