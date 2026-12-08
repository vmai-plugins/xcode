package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.project.HubCredentials
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.store.HubCredentialManager
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for VM Project Hub.
 *
 * Pairs a Hub API key, syncs credentials, and reports Hub connectivity.
 */
@Singleton
class HubConnector @Inject constructor(
    private val hubClient: VmProjectHubClient,
    private val hubCredentialManager: HubCredentialManager,
    private val credentialStore: SecureCredentialStore,
    private val preferencesRepository: UserPreferencesRepository,
) : Connector {

    override val info = ConnectorInfo(
        id = "vm-hub",
        name = "VM Project Hub",
        category = ConnectorCategory.DEV_TOOLS,
        description = "Pair with VM Project Hub to sync projects, credentials, and VPS configuration.",
        capabilities = setOf(ConnectorCapability.TEST_CONNECTION, ConnectorCapability.SYNC, ConnectorCapability.BACKUP),
        requiresConfiguration = true,
    )

    override val status: ConnectorStatus
        get() = when {
            preferencesRepository.preferences.first().hubApiKeyCredentialId != null ->
                ConnectorStatus.CONNECTED
            else -> ConnectorStatus.NOT_CONFIGURED
        }

    override suspend fun status(): ConnectorStatus = this.status

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val baseUrl = prefs.hubBaseUrl.trim().takeIf { it.isNotBlank() } ?: "https://vmstudio.digital"
        return when (val res = hubCredentialManager.read()) {
            is VmResult.Success -> {
                val key = res.value?.let { secret ->
                    try {
                        secret.useAsString { it.trim().takeIf { it.isNotBlank() } }
                    } finally {
                        secret.wipe()
                    }
                }
                if (key.isNullOrBlank()) {
                    ConnectorResult(false, null, "No Hub API key stored")
                } else {
                    when (val testRes = hubClient.testHubKey(key, baseUrl)) {
                        is VmResult.Success -> ConnectorResult(true, "Hub connected at $baseUrl")
                        is VmResult.Failure -> ConnectorResult(false, null, testRes.error.summary ?: "Hub connection test failed")
                    }
                }
            }
            is VmResult.Failure -> ConnectorResult(false, null, res.error.summary ?: "Could not read Hub key")
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val key = settings["key"]?.trim()?.takeIf { it.isNotBlank() }
        val baseUrl = settings["baseUrl"]?.trim()?.takeIf { it.isNotBlank() } ?: "https://vmstudio.digital"
        if (key == null) {
            return ConnectorResult(false, null, "Hub API key is required")
        }
        val secret = digital.vmstudio.code.core.security.model.Secret.of(key)
        return when (val stored = hubCredentialManager.store(secret)) {
            is VmResult.Success -> {
                preferencesRepository.setHubApiKeyCredentialId(stored.value.id)
                preferencesRepository.setHubBaseUrl(baseUrl)
                ConnectorResult(true, "VM Project Hub configured")
            }
            is VmResult.Failure -> ConnectorResult(false, null, stored.error.summary ?: "Could not save Hub key")
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.hubApiKeyCredentialId?.let { credentialStore.delete(it) }
        preferencesRepository.setHubApiKeyCredentialId(null)
        preferencesRepository.setHubBaseUrl("https://vmstudio.digital")
        return ConnectorResult(true, "VM Project Hub disconnected")
    }

    /**
     * Syncs projects from Hub into the local project repository.
     */
    suspend fun syncProjects(): VmResult<Int> = hubClient.syncUniversalProjects()

    /** Returns stored Hub credentials, or null if not configured. */
    suspend fun getStoredCredentials(): HubCredentials? {
        val prefs = preferencesRepository.preferences.first()
        val credId = prefs.hubApiKeyCredentialId
        if (credId.isNullOrBlank()) return null
        return when (val res = hubCredentialManager.read()) {
            is VmResult.Success -> {
                val key = res.value?.let { secret ->
                    try {
                        secret.useAsString { it.trim().takeIf { it.isNotBlank() } }
                    } finally {
                        secret.wipe()
                    }
                }
                if (key.isNullOrBlank()) null else HubCredentials(apiKey = key, baseUrl = prefs.hubBaseUrl)
            }
            is VmResult.Failure -> null
        }
    }
}

/** Minimal Hub credentials carrier. */
data class HubCredentials(
    val apiKey: String,
    val baseUrl: String,
)
