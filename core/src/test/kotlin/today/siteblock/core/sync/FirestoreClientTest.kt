package today.siteblock.core.sync

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FirestoreClientTest {
    @Test fun commitSendsUpdatesTransformsAndPreconditions() {
        val http = FakeTransport(mutableListOf(200 to "{}"))
        val client = FirestoreClient("nell-abc", http, { "id1" })
        client.commit(listOf(FsWrite("devices/android/acks/c1", mapOf("result" to FsValue.Str("applied")), serverTimeField = "appliedAt", mustNotExist = true)))
        assertEquals("https://firestore.googleapis.com/v1/projects/nell-abc/databases/(default)/documents:commit", http.requests[0].url)
        assertEquals("Bearer id1", http.requests[0].headers["Authorization"])
        val write = http.json(0)["writes"]!!.jsonArray[0].jsonObject
        val update = write["update"]!!.jsonObject
        assertEquals("projects/nell-abc/databases/(default)/documents/devices/android/acks/c1", update["name"]!!.jsonPrimitive.content)
        assertEquals(mapOf("result" to FsValue.Str("applied")), FirestoreJson.decodeFields(update["fields"]))
        assertEquals("""[{"fieldPath":"appliedAt","setToServerValue":"REQUEST_TIME"}]""", write["updateTransforms"].toString())
        assertEquals("""{"exists":false}""", write["currentDocument"].toString())
    }

    @Test fun aPlainWriteHasNoPrecondition() {
        val http = FakeTransport(mutableListOf(200 to "{}"))
        FirestoreClient("nell-abc", http, { "id1" }).commit(listOf(FsWrite("devices/android", mapOf("kind" to FsValue.Str("android")), serverTimeField = "lastSeenAt")))
        assertNull(http.json(0)["writes"]!!.jsonArray[0].jsonObject["currentDocument"])
    }

    @Test fun commandsQueryFromACursorAndKeepOnlyDocuments() {
        val http = FakeTransport(
            mutableListOf(
                200 to """[{"readTime":"2026-12-01T00:00:00Z"},{"document":{"name":"projects/nell-abc/databases/(default)/documents/block_commands/c9","fields":{"type":{"stringValue":"blocking_on"},"createdAt":{"integerValue":"5000"}}}}]""",
            ),
        )
        val docs = FirestoreClient("nell-abc", http, { "id1" }).commands(4000, 200)
        assertEquals(listOf(FsDocument("c9", mapOf("type" to FsValue.Str("blocking_on"), "createdAt" to FsValue.Int64(5000)))), docs)
        assertTrue(http.requests[0].url.endsWith("/documents:runQuery"))
        val query = http.json(0)["structuredQuery"]!!.jsonObject
        val filter = query["where"]!!.jsonObject["fieldFilter"]!!.jsonObject
        assertEquals("4000", filter["value"]!!.jsonObject["integerValue"]!!.jsonPrimitive.content)
        assertEquals("GREATER_THAN_OR_EQUAL", filter["op"]!!.jsonPrimitive.content)
        assertEquals("200", query["limit"]!!.jsonPrimitive.content)
    }

    @Test fun unauthorizedDropsTheCachedToken() {
        val http = FakeTransport(mutableListOf(401 to """{"error":{"message":"UNAUTHENTICATED"}}"""))
        var cleared = false
        try {
            FirestoreClient("nell-abc", http, { "id1" }, { cleared = true }).commit(emptyList())
            fail("expected an error")
        } catch (e: SyncException) {
            assertEquals(401, e.status)
            assertTrue(e.message.orEmpty().contains("UNAUTHENTICATED"))
        }
        assertTrue(cleared)
    }

    @Test fun aRejectedQueryIsNotHiddenAsABadReply() {
        val http = FakeTransport(mutableListOf(403 to """{"error":{"message":"PERMISSION_DENIED"}}"""))
        try {
            FirestoreClient("nell-abc", http, { "id1" }).commands(0, 200)
            fail("expected an error")
        } catch (e: SyncException) {
            assertEquals(403, e.status)
        }
    }
}
