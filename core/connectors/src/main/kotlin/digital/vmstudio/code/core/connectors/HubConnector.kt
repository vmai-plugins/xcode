package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.google.GoogleAuthClient
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.store.HubCredentialManager
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for VM Project Hub (X-Brain).
 *
 * Pairs a Hub API key, syncs workspaces/credentials, and reports Hub connectivity.
 */
@Singleton
class HubConnector @Inject constructor(
    private val hubClient: VmProjectHubClient,
    private val hubCredentialManager: HubCredentialManager,
    private val googleAuthClient: GoogleAuthClient,
    private val preferencesRepository: UserPreferencesRepository,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "vm-hub",
        name = "VM Project Hub (X-Brain)",
        category = ConnectorCategory.DEV_TOOLS,
        description = "X-Brain companion: pair via 1-click Google Sign-In or Hub API key to sync workspaces, tasks, OmniRoute AI, and VPS.",
        capabilities = setOf(ConnectorCapability.TEST_CONNECTION, ConnectorCapability.SYNC, ConnectorCapability.BACKUP),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec(
                key = "baseUrl",
                label = "Hub Base URL",
                placeholder = "https://vmstudio.digital",
                isSecret = false,
                defaultValue = "https://vmstudio.digital",
                required = false,
            ),
            ConnectorFieldSpec(
                key = "key",
                label = "Hub API Key (from WordPress X-Brain plugin)",
                placeholder = "vmhub_...",
                isSecret = true,
                required = false,
            ),
        ),
        primaryOAuthLabel = "Continue with Google (X-Brain)",
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val next = if (!hubClient.getEffectiveHubKey().isNullOrBlank()) {
            ConnectorStatus.CONFIGURED
        } else {
            ConnectorStatus.NOT_CONFIGURED
        }
        cachedStatus = next
        return next
    }

    override suspend fun currentFieldValues(): Map<String, String> {
        val prefs = preferencesRepository.preferences.first()
        return mapOf("baseUrl" to prefs.hubBaseUrl.ifBlank { "https://vmstudio.digital" })
    }

    override suspend fun startOneClickOAuth(openUrl: (String) -> Unit): ConnectorResult {
        cachedStatus = ConnectorStatus.CONNECTING
        val url = googleAuthClient.buildAuthorizationUri().toString()
        openUrl(url)
        return ConnectorResult(
            success = true,
            message = "Complete Google Sign-In in your browser to pair X-Brain…",
        )
    }

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val baseUrl = prefs.hubBaseUrl.trim().ifBlank { "https://vmstudio.digital" }
        val key = hubClient.getEffectiveHubKey()
        if (key.isNullOrBlank()) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(false, null, "Not paired with X-Brain. Sign in with Google above or enter your Hub API key.")
        }
        return when (val testRes = hubClient.testHubKey(key, baseUrl)) {
            is VmResult.Success -> {
                cachedStatus = ConnectorStatus.CONNECTED
                ConnectorResult(true, "Hub connected at $baseUrl (${testRes.value} workspaces)")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, testRes.error.displayText())
            }
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val baseUrl = settings["baseUrl"]?.trim()?.takeIf { it.isNotBlank() } ?: "https://vmstudio.digital"
        val key = settings["key"]?.trim()?.takeIf { it.isNotBlank() }
        if (key == null) {
            preferencesRepository.setHubBaseUrl(baseUrl)
            cachedStatus = status()
            return ConnectorResult(true, "Hub base URL updated to $baseUrl")
        }
        return when (val stored = hubCredentialManager.store(key)) {
            is VmResult.Success -> {
                preferencesRepository.setHubBaseUrl(baseUrl)
                cachedStatus = ConnectorStatus.CONNECTED
                val syncSuffix = when (hubClient.syncHubCredentialsAndVps()) {
                    is VmResult.Success -> " (OmniRoute, GitHub & VPS credentials synced)"
                    is VmResult.Failure -> ""
                }
                ConnectorResult(true, "VM Project Hub connected at $baseUrl$syncSuffix")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, stored.error.displayText())
            }
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        hubClient.revokeGoogleSession()
        hubCredentialManager.clear()
        preferencesRepository.setHubUserTokenCredential(null)
        preferencesRepository.setHubBaseUrl("https://vmstudio.digital")
        cachedStatus = status()
        return ConnectorResult(true, "VM Project Hub disconnected")
    }

    /** Syncs projects, OmniRoute AI key/URL, and VPS credentials from Hub plugin. */
    suspend fun syncProjects(): VmResult<Int> {
        hubClient.syncHubCredentialsAndVps()
        return hubClient.syncUniversalProjects()
    }
}
