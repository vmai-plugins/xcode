package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.whatsapp.EvolutionApiClient
import digital.vmstudio.code.core.connectors.whatsapp.EvolutionConfig
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class EvolutionApiConnector @Inject constructor(
    private val evolutionClient: EvolutionApiClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) : Connector {

    override val info = ConnectorInfo(
        id = "evolution-api",
        name = "WhatsApp (Evolution API)",
        category = ConnectorCategory.COMMUNICATION,
        description = "Send WhatsApp messages and check instance status via Evolution API.",
        capabilities = setOf(ConnectorCapability.SEND_MESSAGE, ConnectorCapability.TEST_CONNECTION),
        requiresConfiguration = true,
    )

    override val status: ConnectorStatus
        get() = when {
            preferencesRepository.preferences.first().evolutionApiKeyCredentialId != null &&
                preferencesRepository.preferences.first().evolutionApiInstance.isNotBlank() ->
                ConnectorStatus.CONNECTED
            else -> ConnectorStatus.NOT_CONFIGURED
        }

    override suspend fun status(): ConnectorStatus = this.status

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val baseUrl = prefs.evolutionApiBaseUrl
        val instance = prefs.evolutionApiInstance
        val credId = prefs.evolutionApiKeyCredentialId
        if (baseUrl.isBlank() || instance.isBlank() || credId.isNullOrBlank()) {
            return ConnectorResult(false, null, "Base URL, instance, and API key are required")
        }
        return when (val res = credentialStore.read(credId)) {
            is VmResult.Success -> {
                val key = res.value.useAsString { it.trim().takeIf { it.isNotBlank() } }
                res.value.wipe()
                if (key.isNullOrBlank()) {
                    ConnectorResult(false, null, "Stored API key is empty")
                } else {
                    val config = EvolutionConfig(baseUrl = baseUrl, apiKey = key, instance = instance)
                    when (val checkRes = evolutionClient.checkConnection(config)) {
                        is VmResult.Success -> {
                            val connected = checkRes.value
                            ConnectorResult(
                                success = connected,
                                message = if (connected) "WhatsApp instance is online and connected" else "Instance reached but WhatsApp Web is not linked",
                                error = if (connected) null else "WhatsApp Web not linked",
                            )
                        }
                        is VmResult.Failure -> ConnectorResult(false, null, checkRes.error.summary ?: "Connection test failed")
                    }
                }
            }
            is VmResult.Failure -> ConnectorResult(false, null, res.error.summary ?: "Could not read stored key")
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val baseUrl = settings["baseUrl"]?.trim()?.takeIf { it.isNotBlank() } ?: ""
        val instance = settings["instance"]?.trim()?.takeIf { it.isNotBlank() } ?: ""
        val key = settings["apiKey"]?.trim()?.takeIf { it.isNotBlank() }
        if (baseUrl.isBlank() || instance.isBlank() || key == null) {
            return ConnectorResult(false, null, "Base URL, instance, and API key are required")
        }
        val secret = digital.vmstudio.code.core.security.model.Secret.of(key)
        return when (val stored = credentialStore.put(
            type = digital.vmstudio.code.core.security.model.SecretType.GENERIC,
            label = "Evolution API Key",
            secret = secret,
        )) {
            is VmResult.Success -> {
                preferencesRepository.setEvolutionApiSettings(
                    baseUrl = baseUrl,
                    instance = instance,
                    recipientNumber = settings["recipientNumber"]?.trim().orEmpty(),
                    notificationsEnabled = settings["notificationsEnabled"] == "true",
                )
                preferencesRepository.setEvolutionApiKeyCredential(stored.value.id)
                ConnectorResult(true, "WhatsApp (Evolution API) configured")
            }
            is VmResult.Failure -> ConnectorResult(false, null, stored.error.summary ?: "Could not save API key")
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.evolutionApiKeyCredentialId?.let { credentialStore.delete(it) }
        preferencesRepository.setEvolutionApiKeyCredential(null)
        preferencesRepository.setEvolutionApiSettings(
            baseUrl = "",
            instance = "",
            recipientNumber = "",
            notificationsEnabled = false,
        )
        return ConnectorResult(true, "WhatsApp (Evolution API) disconnected")
    }
}
