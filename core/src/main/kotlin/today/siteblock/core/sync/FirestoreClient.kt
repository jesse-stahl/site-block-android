package today.siteblock.core.sync

import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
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

/** A stable paging position: the last document's createdAt value (as stored) and id. */
data class CommandCursor(val createdAt: FsValue, val id: String)

/** One page of block_commands plus the server's time when it was read (null if the reply didn't say). */
data class CommandPage(val docs: List<FsDocument>, val serverTimeMs: Long?)

/** The Firestore calls nell sync needs. An interface so SyncEngine tests use a fake. Blocking. */
interface FirestoreApi {
    fun commit(writes: List<FsWrite>)

    /** Commands with createdAt >= [sinceCreatedAt], ordered by (createdAt, id), strictly after [after], at most [limit]. */
    fun commands(sinceCreatedAt: Long, after: CommandCursor?, limit: Int): CommandPage

    /** Which of [ids] this phone has already acked (devices/android/acks/{id} exists). The rules let it read its own acks. */
    fun ackedIds(ids: List<String>): Set<String>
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

    override fun commands(sinceCreatedAt: Long, after: CommandCursor?, limit: Int): CommandPage {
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
                    add(buildJsonObject { putJsonObject("field") { put("fieldPath", "__name__") }; put("direction", "ASCENDING") })
                }
                if (after != null) {
                    putJsonObject("startAt") {
                        putJsonArray("values") {
                            add(FirestoreJson.encode(after.createdAt))
                            add(buildJsonObject { put("referenceValue", "$root/block_commands/${after.id}") })
                        }
                        put("before", false)
                    }
                }
                put("limit", limit)
            }
        }
        val res = post(":runQuery", body.toString())
        val rows = runCatching { Json.parseToJsonElement(res.body) as? JsonArray }.getOrNull() ?: throw SyncException("Unexpected reply from Firestore.")
        val docs = rows.mapNotNull { row ->
            val doc = (row as? JsonObject)?.get("document") as? JsonObject ?: return@mapNotNull null
            val name = doc.str("name") ?: return@mapNotNull null
            FsDocument(name.substringAfterLast('/'), FirestoreJson.decodeFields(doc["fields"]))
        }
        val readTime = rows.firstNotNullOfOrNull { (it as? JsonObject)?.str("readTime") }?.let { parseRfc3339(it) }
        return CommandPage(docs, readTime ?: res.headers["date"]?.let { parseHttpDate(it) })
    }

    /** One batchGet per [BATCH_GET_MAX] ids; a missing document isn't acked. */
    override fun ackedIds(ids: List<String>): Set<String> {
        val found = mutableSetOf<String>()
        for (chunk in ids.distinct().chunked(BATCH_GET_MAX)) {
            val body = buildJsonObject {
                putJsonArray("documents") { chunk.forEach { add("$root/devices/${CommandParser.DEVICE_ID}/acks/$it") } }
            }
            val res = post(":batchGet", body.toString())
            val rows = runCatching { Json.parseToJsonElement(res.body) as? JsonArray }.getOrNull() ?: throw SyncException("Unexpected reply from Firestore.")
            for (row in rows) {
                val doc = (row as? JsonObject)?.get("found") as? JsonObject ?: continue
                doc.str("name")?.let { found += it.substringAfterLast('/') }
            }
        }
        return found.intersect(ids.toSet())
    }

    private fun post(suffix: String, body: String): HttpResponse {
        val res = http.send(
            HttpRequest(
                "POST", "https://firestore.googleapis.com/v1/$root$suffix",
                mapOf("Content-Type" to "application/json", "Authorization" to "Bearer ${token()}"), body,
            ),
        )
        if (res.status == 401) onUnauthorized()
        if (res.status !in 200..299) throw SyncException("Firestore said ${res.status}: ${errorMessage(res.body)}", res.status)
        return res
    }

    companion object {
        const val BATCH_GET_MAX = 100

        /** "2026-12-01T12:00:00.123456Z" (runQuery readTime) to epoch ms, or null. */
        fun parseRfc3339(text: String): Long? = runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()

        /** An HTTP Date header ("Tue, 01 Dec 2026 12:00:00 GMT") to epoch ms, or null. */
        fun parseHttpDate(text: String): Long? =
            runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
    }
}
