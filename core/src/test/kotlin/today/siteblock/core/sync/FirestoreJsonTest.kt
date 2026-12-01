package today.siteblock.core.sync

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FirestoreJsonTest {
    private fun parse(text: String) = Json.parseToJsonElement(text)

    @Test fun everyKindRoundTrips() {
        val value = FsValue.MapV(
            mapOf(
                "s" to FsValue.Str("x"), "i" to FsValue.Int64(1_796_126_400_000), "d" to FsValue.Dbl(1.5), "b" to FsValue.Bool(true),
                "n" to FsValue.Null, "a" to FsValue.Arr(listOf(FsValue.Str("mac"), FsValue.Int64(2))),
            ),
        )
        assertEquals(value, FirestoreJson.decode(parse(FirestoreJson.encode(value).toString())))
    }

    @Test fun integersTravelAsStringsAndWholeDoublesCount() {
        assertEquals(42L, FirestoreJson.decode(parse("""{"integerValue":"42"}"""))?.asLong)
        assertEquals(7L, FirestoreJson.decode(parse("""{"doubleValue":7.0}"""))?.asLong)
        assertNull(FirestoreJson.decode(parse("""{"doubleValue":7.5}"""))?.asLong)
        assertNull(FirestoreJson.decode(parse("""{"geoPointValue":{}}""")))
        assertEquals("""{"integerValue":"5"}""", FirestoreJson.encode(FsValue.Int64(5)).toString())
    }

    @Test fun documentFieldsSkipUnknownKinds() {
        val fields = FirestoreJson.decodeFields(parse("""{"type":{"stringValue":"blocking_on"},"where":{"geoPointValue":{}}}"""))
        assertEquals(mapOf("type" to FsValue.Str("blocking_on")), fields)
        assertEquals(emptyMap<String, FsValue>(), FirestoreJson.decodeFields(null))
    }
}
