package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.ai.omniroute.OmniRouteProvider
import digital.vmstudio.code.core.ai.omniroute.normalizeBaseUrl
import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for the OmniRoute AI Gateway (`https://ai.vmstudio.digital`).
 *
 * Supports 1-click credential & model sync directly from the paired VM Project Hub (X-Brain)
 * plugin as well as manual gateway URL, API key, and model overrides.
 */
@Singleton
class OmniRouteConnector @Inject constructor(
    private val omniRouteProvider: OmniRouteProvider,
    private val hubClient: VmProjectHubClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "omniroute",
        name = "OmniRoute AI Gateway",
        category = ConnectorCategory.AI,
        description = "100% compatible OpenAI & Anthropic gateway (default ai.vmstudio.digital) synced with X-Brain.",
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
        val prefs = preferencesRepository.preferences.first()
        val credId = prefs.aiApiKeyCredentialId
        val hasValidKey = credId != null && credentialStore.reference(credId) is VmResult.Success
        val next = if (hasValidKey && prefs.aiBaseUrl.isNotBlank()) {
            ConnectorStatus.CONNECTED
        } else {
            ConnectorStatus.NOT_CONFIGURED
        }
        cachedStatus = next
        return next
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
        return when (val syncRes = hubClient.syncHubCredentialsAndVps()) {
            is VmResult.Failure -> {
                cachedStatus = status()
                ConnectorResult(
                    success = false,
                    error = "X-Brain credential sync failed: ${syncRes.error.displayText()}",
                )
            }
            is VmResult.Success -> testConnection()
        }
    }

    override suspend fun testConnection(): ConnectorResult {
        var prefs = preferencesRepository.preferences.first()
        if (prefs.aiBaseUrl.isBlank()) {
            preferencesRepository.setAiBaseUrl(UserPreferences.DEFAULT_AI_BASE_URL)
        }
        val aiKeyId = prefs.aiApiKeyCredentialId
        val credMissing = aiKeyId == null ||
            credentialStore.reference(aiKeyId) is VmResult.Failure
        if (credMissing && !hubClient.getEffectiveHubKey().isNullOrBlank()) {
            // Auto-pull OmniRoute key & URL from paired X-Brain Hub plugin
            hubClient.syncHubCredentialsAndVps()
            prefs = preferencesRepository.preferences.first()
        }
        if (prefs.aiApiKeyCredentialId == null) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(
                success = false,
                error = "No OmniRoute API key configured. Tap 'Sync Key & Model from X-Brain Plugin' or enter one below.",
            )
        }
        return when (val res = omniRouteProvider.checkHealth(null)) {
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, res.error.displayText())
            }
            is VmResult.Success -> {
                val health = res.value
                if (health.isAvailable) {
                    if (health.availableModels.isNotEmpty()) {
                        val effectiveFree = health.freeModels.ifEmpty { prefs.aiFreeModelIds }
                        preferencesRepository.setAiModels(health.availableModels, effectiveFree)
                    }
                    cachedStatus = ConnectorStatus.CONNECTED
                    val count = health.availableModels.size
                    val dialect = health.version ?: "OpenAI Chat"
                    ConnectorResult(
                        success = true,
                        message = "Connected to ${health.endpoint} ($dialect · $count models · ${health.latencyMillis}ms)",
                    )
                } else {
                    cachedStatus = ConnectorStatus.ERROR
                    ConnectorResult(
                        success = false,
                        error = health.diagnosis ?: "OmniRoute gateway ${health.endpoint} is unreachable",
                    )
                }
            }
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val rawUrl = settings["baseUrl"]?.trim()?.takeIf { it.isNotBlank() }
            ?: UserPreferences.DEFAULT_AI_BASE_URL
        val normalizedUrl = normalizeBaseUrl(rawUrl)
        if (normalizedUrl.isBlank()) {
            return ConnectorResult(false, null, "Enter a valid HTTP/HTTPS gateway URL (e.g. ${UserPreferences.DEFAULT_AI_BASE_URL}).")
        }
        val currentPrefs = preferencesRepository.preferences.first()
        if (normalizedUrl != normalizeBaseUrl(currentPrefs.aiBaseUrl)) {
            preferencesRepository.clearAiModels()
        }
        preferencesRepository.setAiBaseUrl(normalizedUrl)

        val model = settings["model"]?.trim()?.takeIf { it.isNotBlank() }
        if (model != null) {
            preferencesRepository.setAiModel(model, currentPrefs.aiModelPreset)
        }

        val apiKey = settings["apiKey"]?.trim()?.takeIf { it.isNotBlank() }
        if (apiKey != null) {
            val previousId = currentPrefs.aiApiKeyCredentialId
            val secret = Secret.of(apiKey)
            val stored = try {
                credentialStore.put(
                    type = SecretType.AI_API_KEY,
                    label = "AI gateway key",
                    secret = secret,
                )
            } finally {
                secret.wipe()
            }
            when (stored) {
                is VmResult.Failure -> {
                    cachedStatus = ConnectorStatus.ERROR
                    return ConnectorResult(false, null, stored.error.displayText())
                }
                is VmResult.Success -> {
                    preferencesRepository.setAiApiKeyCredentialId(stored.value.id)
                    previousId?.takeIf { it != stored.value.id }?.let { oldId ->
                        runCatching { credentialStore.delete(oldId) }
                    }
                }
            }
        }
        return testConnection()
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.aiApiKeyCredentialId?.let { runCatching { credentialStore.delete(it) } }
        preferencesRepository.setAiApiKeyCredentialId(null)
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "OmniRoute API key cleared (base URL kept at ${prefs.aiBaseUrl})")
    }
}
