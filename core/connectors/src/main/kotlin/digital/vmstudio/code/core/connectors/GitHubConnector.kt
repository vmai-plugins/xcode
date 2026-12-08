package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for GitHub.
 *
 * Wraps GitHubRepositoryClient and GitHubAuthCoordinator-owned state so the
 * connectors screen can test GitHub access generically.
 */
@Singleton
class GitHubConnector @Inject constructor(
    private val githubClient: GitHubRepositoryClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) : Connector {

    override val info = ConnectorInfo(
        id = "github",
        name = "GitHub",
        category = ConnectorCategory.DEV_TOOLS,
        description = "Clone repositories, read files, and sync project sources from GitHub.",
        capabilities = setOf(ConnectorCapability.LIST_FILES, ConnectorCapability.READ_FILE, ConnectorCapability.TEST_CONNECTION),
        requiresConfiguration = true,
    )

    override val status: ConnectorStatus
        get() = when {
            preferencesRepository.preferences.first().githubTokenCredentialId != null ->
                ConnectorStatus.CONNECTED
            else -> ConnectorStatus.NOT_CONFIGURED
        }

    override suspend fun status(): ConnectorStatus = this.status

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val credId = prefs.githubTokenCredentialId
        if (credId.isNullOrBlank()) {
            return ConnectorResult(false, null, "No GitHub token configured")
        }
        return when (val res = credentialStore.read(credId)) {
            is VmResult.Success -> {
                val token = res.value.useAsString { it.trim().takeIf { it.isNotBlank() } }
                res.value.wipe()
                if (token.isNullOrBlank()) {
                    ConnectorResult(false, null, "Stored GitHub token is empty")
                } else {
                    when (val res = githubClient.hasToken()) {
                        true -> ConnectorResult(true, "GitHub connected")
                        false -> ConnectorResult(false, null, "GitHub token rejected")
                    }
                }
            }
            is VmResult.Failure -> ConnectorResult(false, null, res.error.summary ?: "Could not read stored token")
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val token = settings["token"]?.trim()?.takeIf { it.isNotBlank() }
        if (token == null) {
            return ConnectorResult(false, null, "GitHub personal access token is required")
        }
        val secret = digital.vmstudio.code.core.security.model.Secret.of(token)
        return when (val stored = credentialStore.put(
            type = digital.vmstudio.code.core.security.model.SecretType.GENERIC,
            label = "GitHub Token",
            secret = secret,
        )) {
            is VmResult.Success -> {
                preferencesRepository.setGithubConnection(stored.value.id, settings["username"]?.trim().orNull())
                ConnectorResult(true, "GitHub configured")
            }
            is VmResult.Failure -> ConnectorResult(false, null, stored.error.summary ?: "Could not save token")
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.githubTokenCredentialId?.let { credentialStore.delete(it) }
        preferencesRepository.setGithubConnection(null, null)
        return ConnectorResult(true, "GitHub disconnected")
    }
}
