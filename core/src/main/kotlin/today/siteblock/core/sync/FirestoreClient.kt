package today.siteblock.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One document write. [serverTimeField] gets the server's time; [mustNotExist] makes it create-only (acks). */
data class FsWrite(
    val path: String,
    val fields: Map<String, FsValue>,
    val serverTimeField: String? = null,
    val mustNotExist: Boolean = false,
)

data class FsDocument(val id: String, val fields: Map<String, FsValue>)

/** The two Firestore calls nell sync needs. An interface so SyncEngine tests use a fake. Blocking. */
interface FirestoreApi {
    fun commit(writes: List<FsWrite>)
    fun commands(sinceCreatedAt: Long, limit: Int): List<FsDocument>
}

/** Firestore over REST with this phone's ID token. Reads block_commands; writes only under devices/android (the rules refuse the rest). */
class FirestoreClient(
    private val projectId: String,
    private val http: HttpTransport,
    private val token: () -> String,
    private val onUnauthorized: () -> Unit = {},
) : FirestoreApi {

    private val root: String get() = "projects/$projectId/databases/(default)/documents"

    override fun commit(writes: List<FsWrite>) {
        val body = buildJsonObject {
            putJsonArray("writes") {
                for (w in writes) {
                    add(
                        buildJsonObject {
                            putJsonObject("update") {
                                put("name", "$root/${w.path}")
                                put("fields", FirestoreJson.encodeFields(w.fields))
                            }
                            w.serverTimeField?.let { field ->
                                putJsonArray("updateTransforms") {
                                    add(buildJsonObject { put("fieldPath", field); put("setToServerValue", "REQUEST_TIME") })
                                }
                            }
                            if (w.mustNotExist) putJsonObject("currentDocument") { put("exists", false) }
                        },
                    )
                }
            }
        }
        post(":commit", body.toString())
    }

    override fun commands(sinceCreatedAt: Long, limit: Int): List<FsDocument> {
        val body = buildJsonObject {
            putJsonObject("structuredQuery") {
                putJsonArray("from") { add(buildJsonObject { put("collectionId", "block_commands") }) }
                putJsonObject("where") {
                    putJsonObject("fieldFilter") {
                        putJsonObject("field") { put("fieldPath", "createdAt") }
                        put("op", "GREATER_THAN_OR_EQUAL")
                        putJsonObject("value") { put("integerValue", sinceCreatedAt.toString()) }
                    }
                }
                putJsonArray("orderBy") {
                    add(buildJsonObject { putJsonObject("field") { put("fieldPath", "createdAt") }; put("direction", "ASCENDING") })
                }
                put("limit", limit)
            }
        }
        val text = post(":runQuery", body.toString())
        val rows = runCatching { Json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: throw SyncException("Unexpected reply from Firestore.")
        return rows.mapNotNull { row ->
            val doc = (row as? JsonObject)?.get("document") as? JsonObject ?: return@mapNotNull null
            val name = doc.str("name") ?: return@mapNotNull null
            FsDocument(name.substringAfterLast('/'), FirestoreJson.decodeFields(doc["fields"]))
        }
    }

    private fun post(suffix: String, body: String): String {
        val res = http.send(
            HttpRequest(
                "POST", "https://firestore.googleapis.com/v1/$root$suffix",
                mapOf("Content-Type" to "application/json", "Authorization" to "Bearer ${token()}"), body,
            ),
        )
        if (res.status == 401) onUnauthorized()
        if (res.status !in 200..299) throw SyncException("Firestore said ${res.status}: ${errorMessage(res.body)}", res.status)
        return res.body
    }
}
