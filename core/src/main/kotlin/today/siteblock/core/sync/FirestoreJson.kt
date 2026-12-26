package today.siteblock.core.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A Firestore REST `Value`, only the kinds SiteBlock reads and writes (nell's Firestore is reached over plain REST). */
sealed interface FsValue {
    data class Str(val value: String) : FsValue
    data class Int64(val value: Long) : FsValue
    data class Dbl(val value: Double) : FsValue
    data class Bool(val value: Boolean) : FsValue
    data object Null : FsValue
    data class Timestamp(val value: String) : FsValue
    data class Arr(val values: List<FsValue>) : FsValue
    data class MapV(val fields: Map<String, FsValue>) : FsValue
}

val FsValue.asString: String? get() = (this as? FsValue.Str)?.value

/** Integers, and doubles that hold a whole number (nell's Admin SDK writes JS numbers either way). */
val FsValue.asLong: Long?
    get() = when (this) {
        is FsValue.Int64 -> value
        is FsValue.Dbl -> if (value % 1.0 == 0.0 && kotlin.math.abs(value) < 9e15) value.toLong() else null
        else -> null
    }

val FsValue.asList: List<FsValue>? get() = (this as? FsValue.Arr)?.values

val FsValue.asMap: Map<String, FsValue>? get() = (this as? FsValue.MapV)?.fields

object FirestoreJson {
    /** The REST JSON form, e.g. {"integerValue":"42"} (integers travel as strings). */
    fun encode(value: FsValue): JsonObject = when (value) {
        is FsValue.Str -> buildJsonObject { put("stringValue", value.value) }
        is FsValue.Int64 -> buildJsonObject { put("integerValue", value.value.toString()) }
        is FsValue.Dbl -> buildJsonObject { put("doubleValue", value.value) }
        is FsValue.Bool -> buildJsonObject { put("booleanValue", value.value) }
        FsValue.Null -> buildJsonObject { put("nullValue", JsonNull) }
        is FsValue.Timestamp -> buildJsonObject { put("timestampValue", value.value) }
        is FsValue.Arr -> buildJsonObject { putJsonObject("arrayValue") { putJsonArray("values") { value.values.forEach { add(encode(it)) } } } }
        is FsValue.MapV -> buildJsonObject { putJsonObject("mapValue") { put("fields", encodeFields(value.fields)) } }
    }

    fun encodeFields(fields: Map<String, FsValue>): JsonObject = JsonObject(fields.mapValues { encode(it.value) })

    /** Parses the REST JSON form. Kinds SiteBlock doesn't use (geo points, references, bytes) give null. */
    fun decode(element: JsonElement): FsValue? {
        val o = element as? JsonObject ?: return null
        o["stringValue"]?.let { v -> return (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { FsValue.Str(it) } }
        o["integerValue"]?.let { v -> return (v as? JsonPrimitive)?.content?.toLongOrNull()?.let { FsValue.Int64(it) } }
        o["doubleValue"]?.let { v -> return (v as? JsonPrimitive)?.doubleOrNull?.let { FsValue.Dbl(it) } }
        o["booleanValue"]?.let { v -> return (v as? JsonPrimitive)?.booleanOrNull?.let { FsValue.Bool(it) } }
        if (o.containsKey("nullValue")) return FsValue.Null
        o["timestampValue"]?.let { v -> return (v as? JsonPrimitive)?.content?.let { FsValue.Timestamp(it) } }
        o["arrayValue"]?.let { v ->
            val values = (v as? JsonObject)?.get("values") as? JsonArray ?: return FsValue.Arr(emptyList())
            return FsValue.Arr(values.map { decode(it) ?: return null })
        }
        o["mapValue"]?.let { v -> return FsValue.MapV(decodeFields((v as? JsonObject)?.get("fields"))) }
        return null
    }

    /** A document's `fields`. Fields of a kind SiteBlock doesn't use are skipped, never guessed. */
    fun decodeFields(element: JsonElement?): Map<String, FsValue> {
        val o = element as? JsonObject ?: return emptyMap()
        return buildMap { for ((key, value) in o) decode(value)?.let { put(key, it) } }
    }
}
