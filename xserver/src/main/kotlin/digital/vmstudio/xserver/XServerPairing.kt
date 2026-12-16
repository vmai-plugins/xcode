package digital.vmstudio.xserver

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class PairedDevice(
    val id: String,
    val name: String,
    val publicKeySha256: String,
    val pairedAtMillis: Long,
    val expiresAtMillis: Long,
)

internal object XServerPairing {
    private const val PREFS = "xserver_pairing"
    private const val KEY_DEVICES = "paired_devices"
    private const val DEFAULT_LEASE_MILLIS = 30L * 24 * 60 * 60 * 1000

    fun pair(context: Context, name: String, publicKeySha256: String, leaseMillis: Long = DEFAULT_LEASE_MILLIS): PairedDevice {
        require(name.trim().isNotBlank()) { "Device name is required" }
        require(publicKeySha256.trim().isNotBlank()) { "Public key fingerprint is required" }

        val now = System.currentTimeMillis()
        val device = PairedDevice(
            id = UUID.randomUUID().toString(),
            name = name.trim().take(128),
            publicKeySha256 = publicKeySha256.trim(),
            pairedAtMillis = now,
            expiresAtMillis = now + leaseMillis.coerceIn(60_000L, 365L * 24 * 60 * 60 * 1000),
        )

        val devices = devices(context).toMutableList()
        devices.removeAll { it.publicKeySha256 == device.publicKeySha256 }
        devices += device
        save(context, devices)
        return device
    }

    fun revoke(context: Context, deviceId: String) {
        save(context, devices(context).filterNot { it.id == deviceId })
    }

    fun revokeAll(context: Context) {
        save(context, emptyList())
    }

    fun devices(context: Context): List<PairedDevice> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DEVICES, "[]")
            .orEmpty()
        val now = System.currentTimeMillis()
        val array = runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
        val devices = mutableListOf<PairedDevice>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val device = PairedDevice(
                id = item.optString("id"),
                name = item.optString("name"),
                publicKeySha256 = item.optString("publicKeySha256"),
                pairedAtMillis = item.optLong("pairedAtMillis"),
                expiresAtMillis = item.optLong("expiresAtMillis"),
            )
            if (device.id.isNotBlank() && device.publicKeySha256.isNotBlank() && device.expiresAtMillis > now) {
                devices += device
            }
        }
        if (devices.size != array.length()) save(context, devices)
        return devices
    }

    fun isPaired(context: Context, publicKeySha256: String): Boolean {
        val fingerprint = publicKeySha256.trim()
        return fingerprint.isNotBlank() && devices(context).any { it.publicKeySha256 == fingerprint }
    }

    private fun save(context: Context, devices: List<PairedDevice>) {
        val array = JSONArray()
        devices.forEach { device ->
            array.put(JSONObject()
                .put("id", device.id)
                .put("name", device.name)
                .put("publicKeySha256", device.publicKeySha256)
                .put("pairedAtMillis", device.pairedAtMillis)
                .put("expiresAtMillis", device.expiresAtMillis))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICES, array.toString())
            .apply()
    }
}
