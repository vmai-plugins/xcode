package digital.vmstudio.code.core.network.xserver

import android.content.Context

/** Persists X-Server TLS certificates by node ID for trust-on-first-use. */
class XServerTrustStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun fingerprint(nodeId: String): String? =
        prefs.getString("tls_${nodeId.trim()}", null)?.takeIf { it.isNotBlank() }

    fun trust(nodeId: String, fingerprint: String): Boolean {
        val id = nodeId.trim()
        val pin = fingerprint.trim()
        if (id.isBlank() || pin.isBlank()) return false
        val previous = fingerprint(id)
        if (previous != null && previous != pin) return false
        prefs.edit().putString("tls_$id", pin).apply()
        return true
    }

    fun forget(nodeId: String) {
        prefs.edit().remove("tls_${nodeId.trim()}").apply()
    }

    fun forgetAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS = "xserver_trust"
    }
}
