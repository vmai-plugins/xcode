package digital.vmstudio.code.core.network.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Shared lenient JSON instance for API/gateway responses and tool codecs. */
val VmLenientJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/** Shared lenient JSON instance that preserves default field values during encoding. */
val VmLenientJsonWithDefaults: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
}

/** Returns the value if [key] holds a strict JSON string primitive. */
fun JsonObject.jsonString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Returns the primitive content for [key], excluding literal `"null"`. */
fun JsonObject.jsonLooseString(key: String): String? =
    (this[key] as? JsonPrimitive)?.content?.takeUnless { it == "null" }

/** Parses an integer from an int or numeric double primitive. */
fun JsonObject.jsonInt(key: String): Int? {
    val raw = (this[key] as? JsonPrimitive)?.content ?: return null
    return raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt()
}

/** Parses a long from a long or numeric double primitive. */
fun JsonObject.jsonLong(key: String): Long? {
    val raw = (this[key] as? JsonPrimitive)?.content ?: return null
    return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
}

/** Parses a strict boolean primitive (`true`/`false`). */
fun JsonObject.jsonBoolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
