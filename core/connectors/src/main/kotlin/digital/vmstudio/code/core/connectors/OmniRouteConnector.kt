package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.ai.provider.AiProviderRegistry
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for the OmniRoute AI Gateway (`https://ai.vmstudio.digital`).
 *
 * Supports credential/model sync from the paired VM Project Hub and manual gateway settings.
 */
@Singleton
class OmniRouteConnector @Inject constructor(
    private val hubClient: VmProjectHubClient,
    private val aiProviderRegistry: AiProviderRegistry,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "omniroute",
        name = "OmniRoute AI Gateway",
        category = ConnectorCategory.AI,
        description = "Configure and test the OmniRoute AI gateway, or sync its credentials from VM Project Hub.",
        capabilities = setOf(ConnectorCapability.TEST_CONNECTION, ConnectorCapability.SYNC),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec(
                key = "baseUrl",
                label = "Gateway Base URL",
                placeholder = UserPreferences.DEFAULT_AI_BASE_URL,
                isSecret = false,
                defaultValue = UserPreferences.DEFAULT_AI_BASE_URL,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "apiKey",
                label = "OmniRoute API Key (or sync from X-Brain)",
                placeholder = "sk-...",
                isSecret = true,
                required = false,
            ),
            ConnectorFieldSpec(
                key = "model",
                label = "Default Model ID",
                placeholder = UserPreferences.DEFAULT_AI_MODEL_ID,
                isSecret = false,
                defaultValue = UserPreferences.DEFAULT_AI_MODEL_ID,
                required = false,
            ),
        ),
        primaryOAuthLabel = "Sync Key & Model from X-Brain Plugin",
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val credentialId = preferencesRepository.preferences.first().aiApiKeyCredentialId
        cachedStatus = if (credentialId.isNullOrBlank() || credentialStore.reference(credentialId) !is VmResult.Success) {
            ConnectorStatus.NOT_CONFIGURED
        } else if (cachedStatus != ConnectorStatus.CONNECTED && cachedStatus != ConnectorStatus.ERROR) {
            ConnectorStatus.CONFIGURED
        } else {
            cachedStatus
        }
        return cachedStatus
    }

    override suspend fun currentFieldValues(): Map<String, String> {
        val prefs = preferencesRepository.preferences.first()
        return buildMap {
            put("baseUrl", prefs.aiBaseUrl.ifBlank { UserPreferences.DEFAULT_AI_BASE_URL })
            prefs.aiSelectedModelId?.takeIf { it.isNotBlank() }?.let { put("model", it) }
        }
    }

    override suspend fun startOneClickOAuth(openUrl: (String) -> Unit): ConnectorResult {
        cachedStatus = ConnectorStatus.CONNECTING
        return when (val sync = hubClient.syncHubCredentialsAndVps()) {
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, "Could not sync from VM Project Hub: ${sync.error.summary}")
            }
            is VmResult.Success -> testConnection()
        }
    }

    override suspend fun testConnection(): ConnectorResult {
        val provider = aiProviderRegistry.active()
        return when (val result = aiProviderRegistry.checkHealth(provider, serverId = null, forceRefresh = true)) {
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, result.error.displayText())
            }
            is VmResult.Success -> {
                val health = result.value
                cachedStatus = if (health.isAvailable && health.isAuthenticated) ConnectorStatus.CONNECTED else ConnectorStatus.ERROR
                if (cachedStatus == ConnectorStatus.CONNECTED) {
                    ConnectorResult(true, "Gateway reachable · ${health.availableModels.size} model(s) available")
                } else {
                    ConnectorResult(false, null, health.diagnosis ?: "Gateway did not pass its health check")
                }
            }
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val baseUrl = (settings["baseUrl"] ?: preferencesRepository.preferences.first().aiBaseUrl)
            .trim().removeSuffix("/")
        if (baseUrl.toHttpUrlOrNull()?.scheme != "https") {
            return ConnectorResult(false, null, "Enter a valid HTTPS gateway URL")
        }
        val apiKey = settings["apiKey"]?.trim()?.takeIf { it.isNotBlank() }
        if (apiKey != null) {
            val previousId = preferencesRepository.preferences.first().aiApiKeyCredentialId
            val secret = Secret.of(apiKey)
            val stored = try {
                credentialStore.put(SecretType.AI_API_KEY, "OmniRoute API Key", secret)
            } finally {
                secret.wipe()
            }
            when (stored) {
                is VmResult.Failure -> return ConnectorResult(false, null, stored.error.displayText())
                is VmResult.Success -> {
                    preferencesRepository.setAiApiKeyCredentialId(stored.value.id)
                    previousId?.takeIf { it != stored.value.id }?.let { runCatching { credentialStore.delete(it) } }
                }
            }
        }
        preferencesRepository.setAiBaseUrl(baseUrl)
        settings["model"]?.trim()?.takeIf { it.isNotBlank() }?.let { preferencesRepository.setAiModel(it, "custom") }
        val result = testConnection()
        return if (result.success) result else result.copy(error = result.error ?: "Settings were saved, but the gateway check failed")
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.aiApiKeyCredentialId?.let { runCatching { credentialStore.delete(it) } }
        preferencesRepository.setAiApiKeyCredentialId(null)
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "OmniRoute API key removed")
    }
}
