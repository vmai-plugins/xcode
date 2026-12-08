package digital.vmstudio.code.core.ssh.selection

import dagger.Reusable
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.ssh.model.Server
import javax.inject.Inject

/** The reason a server was selected, useful for diagnostics and transparent UI decisions. */
enum class ServerSelectionReason {
    REQUESTED,
    AUTO_CONNECT,
    PREFERRED_REMOTE,
    FIRST_CONNECTED_REMOTE,
    FIRST_REMOTE,
    FIRST_SERVER,
    NONE,
}

data class ServerSelection(
    val server: Server?,
    val reason: ServerSelectionReason,
)

/**
 * Centralizes server selection without changing or provisioning server records.
 * Explicit requests always win; path-based redirection is only used when the
 * requested server is absent or is a local placeholder.
 */
@Reusable
class ServerSelectionResolver @Inject constructor() {

    fun select(
        servers: List<Server>,
        requestedServerId: String? = null,
        autoConnectServerId: String? = null,
        path: String? = null,
    ): ServerSelection {
        val requested = requestedServerId?.let { id -> servers.firstOrNull { it.id == id } }
        if (requested != null && !shouldRedirect(requested, path)) {
            return ServerSelection(requested, ServerSelectionReason.REQUESTED)
        }

        val auto = autoConnectServerId?.let { id -> servers.firstOrNull { it.id == id } }
        if (auto != null && !shouldRedirect(auto, path)) {
            return ServerSelection(auto, ServerSelectionReason.AUTO_CONNECT)
        }

        val remote = servers.filterNot(::isLocalPlaceholder)
        val preferred = remote.firstOrNull(::isPreferredRemote)
        if (preferred != null) return ServerSelection(preferred, ServerSelectionReason.PREFERRED_REMOTE)

        val connected = remote.firstOrNull { it.lastConnectedAtMillis > 0L }
        if (connected != null) return ServerSelection(connected, ServerSelectionReason.FIRST_CONNECTED_REMOTE)

        remote.firstOrNull()?.let { return ServerSelection(it, ServerSelectionReason.FIRST_REMOTE) }
        servers.firstOrNull()?.let { return ServerSelection(it, ServerSelectionReason.FIRST_SERVER) }
        return ServerSelection(null, ServerSelectionReason.NONE)
    }

    private fun shouldRedirect(server: Server, path: String?): Boolean =
        isLinuxPath(path) && isLocalLike(server)

    private fun isLinuxPath(path: String?): Boolean {
        val value = path?.trim()?.lowercase().orEmpty()
        return value.startsWith("/home/") || value.startsWith("/root/") ||
            value.startsWith("/var/") || value.startsWith("/opt/") ||
            value.startsWith("/etc/") || value.startsWith("/vmhub/")
    }

    private fun isLocalLike(server: Server): Boolean =
        server.id == "local" || server.id == "device" ||
            server.host.startsWith("192.168.") || server.host.startsWith("10.") ||
            server.host.startsWith("172.") ||
            server.name.contains("laptop", ignoreCase = true) ||
            server.name.contains("pc", ignoreCase = true) ||
            server.name.contains("msi", ignoreCase = true)

    private fun isLocalPlaceholder(server: Server): Boolean =
        server.id == "local" || server.id == "device" || server.host.isBlank()

    private fun isPreferredRemote(server: Server): Boolean =
        server.id == UserPreferences.SOVEREIGN_VPS_ID || server.isProduction
}
