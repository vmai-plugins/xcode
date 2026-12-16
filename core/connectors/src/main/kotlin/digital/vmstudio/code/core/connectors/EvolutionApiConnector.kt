package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.whatsapp.WhatsAppNotifier
import digital.vmstudio.code.core.connectors.whatsapp.EvolutionApiClient
import digital.vmstudio.code.core.connectors.whatsapp.EvolutionConfig
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class EvolutionApiConnector @Inject constructor(
    private val evolutionClient: EvolutionApiClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
    private val whatsAppNotifier: WhatsAppNotifier,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "evolution-api",
        name = "WhatsApp (Evolution API)",
        category = ConnectorCategory.COMMUNICATION,
        description = "Send WhatsApp messages and check instance status via Evolution API.",
        capabilities = setOf(ConnectorCapability.SEND_MESSAGE, ConnectorCapability.TEST_CONNECTION),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec(
                key = "baseUrl",
                label = "Evolution API Base URL",
                placeholder = "https://evo.example.com",
                isSecret = false,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "instance",
                label = "Instance Name",
                placeholder = "xcodes-alerts",
                isSecret = false,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "apiKey",
                label = "Global / Instance API Key",
                placeholder = "Stored encrypted",
                isSecret = true,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "recipientNumber",
                label = "Default Recipient Phone (optional)",
                placeholder = "+15551234567",
                isSecret = false,
                required = false,
            ),
        ),
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val prefs = preferencesRepository.preferences.first()
        val credId = prefs.evolutionApiKeyCredentialId
        val next = if (credId != null &&
            !prefs.evolutionApiInstance.isNullOrBlank() &&
            credentialStore.reference(credId) is VmResult.Success
        ) {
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
            if (prefs.evolutionApiBaseUrl.isNotBlank()) put("baseUrl", prefs.evolutionApiBaseUrl)
            prefs.evolutionApiInstance?.takeIf { it.isNotBlank() }?.let { put("instance", it) }
            prefs.evolutionApiRecipientNumber?.takeIf { it.isNotBlank() }?.let { put("recipientNumber", it) }
        }
    }

    override fun supportedActions(): List<ConnectorAction> = listOf(ConnectorAction.SEND_TEST_MESSAGE)

    /**
     * Sends a real WhatsApp message through the configured instance.
     *
     * Worth having as a first-class action rather than an extension of
     * [testConnection]: a connection check only proves Evolution API is reachable
     * and its instance is linked. It says nothing about whether a message to a real
     * number is accepted — the failure that actually stops an OTP arriving — and
     * that can only be proved by sending one.
     */
    override suspend fun performAction(action: ConnectorAction): ConnectorResult {
        if (action != ConnectorAction.SEND_TEST_MESSAGE) {
            return ConnectorResult(false, null, "$action is not supported")
        }
        val prefs = preferencesRepository.preferences.first()
        val recipient = prefs.evolutionApiRecipientNumber?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ConnectorResult(false, null, "Set a recipient number before sending a test message")

        val sent = whatsAppNotifier.notifyCustom(
            destination = recipient,
            text = "✅ X-Codes WhatsApp test\n\nIf you can read this, message delivery from your " +
                "Evolution API instance is working.",
        )
        return if (sent) {
            ConnectorResult(true, "Test message sent to $recipient")
        } else {
            ConnectorResult(
                false,
                null,
                "Message was not accepted. Check the instance is linked to WhatsApp Web, " +
                    "the API key is correct, and the number includes its country code.",
            )
        }
    }

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val baseUrl = prefs.evolutionApiBaseUrl
        val instance = prefs.evolutionApiInstance.orEmpty()
        val credId = prefs.evolutionApiKeyCredentialId
        if (baseUrl.isBlank() || instance.isBlank() || credId.isNullOrBlank()) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(false, null, "Base URL, instance, and API key are required")
        }
        return when (val res = credentialStore.read(credId)) {
            is VmResult.Success -> {
                val key = try {
                    res.value.useAsString { it.trim().takeIf { s -> s.isNotBlank() } }
                } finally {
                    res.value.wipe()
                }
                if (key.isNullOrBlank()) {
                    cachedStatus = ConnectorStatus.NOT_CONFIGURED
                    ConnectorResult(false, null, "Stored API key is empty")
                } else {
                    val config = EvolutionConfig(baseUrl = baseUrl, apiKey = key, instance = instance)
                    when (val checkRes = evolutionClient.checkConnection(config)) {
                        is VmResult.Success -> {
                            val connected = checkRes.value
                            cachedStatus = if (connected) ConnectorStatus.CONNECTED else ConnectorStatus.ERROR
                            ConnectorResult(
                                success = connected,
                                message = if (connected) "WhatsApp instance is online and connected" else "Instance reached but WhatsApp Web is not linked",
                                error = if (connected) null else "WhatsApp Web not linked",
                            )
                        }
                        is VmResult.Failure -> {
                            cachedStatus = ConnectorStatus.ERROR
                            ConnectorResult(false, null, checkRes.error.displayText())
                        }
                    }
                }
            }
            is VmResult.Failure -> {
                preferencesRepository.setEvolutionApiKeyCredential(null)
                cachedStatus = ConnectorStatus.NOT_CONFIGURED
                ConnectorResult(false, null, res.error.displayText())
            }
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val baseUrl = settings["baseUrl"]?.trim().orEmpty()
        val instance = settings["instance"]?.trim().orEmpty()
        val key = settings["apiKey"]?.trim()?.takeIf { it.isNotBlank() }
        if (baseUrl.isBlank() || instance.isBlank() || key == null) {
            return ConnectorResult(false, null, "Base URL, instance, and API key are required")
        }
        val previousId = preferencesRepository.preferences.first().evolutionApiKeyCredentialId
        val secret = Secret.of(key)
        val stored = try {
            credentialStore.put(
                type = SecretType.GENERIC,
                label = "Evolution API Key",
                secret = secret,
            )
        } finally {
            secret.wipe()
        }
        return when (stored) {
            is VmResult.Success -> {
                preferencesRepository.setEvolutionApiSettings(
                    baseUrl = baseUrl,
                    instance = instance,
                    recipientNumber = settings["recipientNumber"]?.trim().orEmpty(),
                    notificationsEnabled = settings["notificationsEnabled"] == "true",
                )
                preferencesRepository.setEvolutionApiKeyCredential(stored.value.id)
                // The notifier caches a "not configured" verdict; configuring is the
                // only thing that clears it, and without this a user who fills the
                // settings in after an earlier failed lookup would keep getting silence.
                whatsAppNotifier.resetUnconfiguredCache()
                previousId?.takeIf { it != stored.value.id }?.let { oldId ->
                    runCatching { credentialStore.delete(oldId) }
                }
                cachedStatus = ConnectorStatus.CONNECTED
                ConnectorResult(true, "WhatsApp (Evolution API) configured")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, stored.error.displayText())
            }
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.evolutionApiKeyCredentialId?.let { runCatching { credentialStore.delete(it) } }
        preferencesRepository.setEvolutionApiKeyCredential(null)
        preferencesRepository.setEvolutionApiSettings(
            baseUrl = "",
            instance = "",
            recipientNumber = "",
            notificationsEnabled = false,
        )
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "WhatsApp (Evolution API) disconnected")
    }
}
