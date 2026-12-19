package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.network.xserver.XServerResult
import digital.vmstudio.code.core.project.XServerClusterClient
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class XServerConnector @Inject constructor(
    private val xServerClusterClient: XServerClusterClient,
    private val preferencesRepository: UserPreferencesRepository,
) : Connector {

    override val info = ConnectorInfo(
        id = "xserver",
        name = "X-Server",
        category = ConnectorCategory.DEV_TOOLS,
        description = "Pair an Android phone as a managed X-Server cluster node.",
        capabilities = setOf(
            ConnectorCapability.TEST_CONNECTION,
            ConnectorCapability.SYNC,
        ),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec(
                key = "host",
                label = "X-Server Host / IP",
                placeholder = "192.168.1.50 or phone.tailnet.ts.net",
                isSecret = false,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "pairingToken",
                label = "Pairing Token",
                placeholder = "Paste token shown in X-Server",
                isSecret = true,
                required = true,
            ),
        ),
    )

    override val status: ConnectorStatus
        get() = ConnectorStatus.DISCONNECTED

    override suspend fun status(): ConnectorStatus {
        val prefs = preferencesRepository.preferences.first()
        if (prefs.xServerPairingCredentialId.isNullOrBlank() || prefs.xServerHost.isBlank()) {
            return ConnectorStatus.NOT_CONFIGURED
        }
        return if (testConnection().success) ConnectorStatus.CONNECTED else ConnectorStatus.CONFIGURED
    }

    override suspend fun currentFieldValues(): Map<String, String> =
        mapOf("host" to preferencesRepository.preferences.first().xServerHost)

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val host = prefs.xServerHost.trim()
        val token = xServerClusterClient.storedPairingToken()
        if (host.isBlank() || token.isNullOrBlank()) {
            return ConnectorResult(false, null, "Configure X-Server host and pairing token")
        }
        return when (val result = xServerClusterClient.discover(listOf(host), token)) {
            is XServerResult.Success -> {
                val node = result.value.firstOrNull()
                if (node == null) {
                    ConnectorResult(false, null, "X-Server did not return a valid node")
                } else if (!node.isOnline) {
                    ConnectorResult(false, null, "Node certificate and identity are valid, but heartbeat is unavailable")
                } else {
                    ConnectorResult(true, "Connected to ${node.name} (${node.role})")
                }
            }
            is XServerResult.Failure ->
                ConnectorResult(false, null, result.reason ?: result.summary)
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val host = settings["host"]?.trim().orEmpty()
        val token = settings["pairingToken"]?.trim().orEmpty()
        return when (val result = xServerClusterClient.pair(host, token)) {
            is XServerResult.Success ->
                ConnectorResult(true, "Paired ${result.value.name} (${result.value.nodeId})")
            is XServerResult.Failure ->
                ConnectorResult(false, null, result.reason ?: result.summary)
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        return when (val result = xServerClusterClient.unpair()) {
            is XServerResult.Success ->
                ConnectorResult(true, "X-Server disconnected")
            is XServerResult.Failure ->
                ConnectorResult(false, null, result.reason ?: result.summary)
        }
    }
}
