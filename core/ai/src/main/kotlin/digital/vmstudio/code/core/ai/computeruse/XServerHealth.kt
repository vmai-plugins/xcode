package digital.vmstudio.code.core.ai.computeruse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.HttpUrl

internal fun workerUrl(host: String, port: Int, path: String): HttpUrl {
    require(host.isNotBlank() && '%' !in host) { "Missing or invalid X-Server host" }
    val url = HttpUrl.Builder().scheme("https").host(host).port(port).encodedPath(path).build()
    if (':' !in url.host) {
        val labels = url.host.split('.')
        require(labels.all { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) })
        if (labels.all { label -> label.all { it.isDigit() } }) {
            require(labels.size == 4 && labels.all { (it.toIntOrNull() ?: -1) in 0..255 && it == it.toInt().toString() })
        }
    }
    return url
}

data class XServerHealth(val nodeId: String, val role: String, val batteryPercent: Int, val batteryCharging: Boolean)

internal fun parseWorkerHealth(body: String, expectedNodeId: String): XServerHealth? = try {
    val fields = Json.parseToJsonElement(body).jsonObject
    fun text(value: JsonPrimitive) = value.also { require(it.isString && it.content.isNotBlank()) }.content
    fun scalar(key: String) = fields.getValue(key).jsonPrimitive.also { require(!it.isString) }
    val id = text(fields.getValue("nodeId").jsonPrimitive)
    // A pinned worker can report its Hub routing label separately from its full UUID.
    // Never accept a prefix by itself, or use a registry label in place of TLS verification.
    if (id != expectedNodeId) {
        val canonical = java.util.UUID.fromString(id).toString()
        require(id == canonical)
        val label = text(fields.getValue("clusterId").jsonPrimitive)
        require(label == expectedNodeId && label == "xserver-" + canonical.take(24))
    }
    val role = text(fields.getValue("role").jsonPrimitive)
    text(fields.getValue("deviceName").jsonPrimitive)
    text(fields.getValue("androidVersion").jsonPrimitive)
    require(scalar("apiLevel").int > 0 && scalar("uptimeMillis").long >= 0)
    val battery = scalar("batteryPercent").int
    require(battery in -1..100 && scalar("batteryTemperatureC").double.isFinite())
    for (resource in listOf("StorageBytes", "MemoryBytes")) {
        require(scalar("available$resource").long in 0L..scalar("total$resource").long)
    }
    fields.getValue("lanAddresses").jsonArray.forEach { text(it.jsonPrimitive) }
    XServerHealth(id, role, battery, scalar("batteryCharging").boolean)
} catch (_: IllegalArgumentException) {
    null
} catch (_: NoSuchElementException) {
    null
}

/** Worker hub state as reported by `GET /hub/status`: whether a hub key is
 *  saved, which base URL heartbeats go to, and the last heartbeat outcome
 *  message (e.g. "Heartbeat OK · this phone is live in X-Brain cluster"). */
data class HubStatus(val configured: Boolean, val baseUrl: String, val lastHeartbeat: String)

internal fun parseHubStatus(body: String): HubStatus? = try {
    val fields = Json.parseToJsonElement(body).jsonObject
    fun stringField(key: String) = fields.getValue(key).jsonPrimitive
        .also { require(it.isString) }.content
    val configured = fields.getValue("configured").jsonPrimitive
        .also { require(!it.isString) }.boolean
    HubStatus(configured, stringField("baseUrl"), stringField("lastHeartbeat"))
} catch (_: IllegalArgumentException) {
    null
} catch (_: NoSuchElementException) {
    null
}
