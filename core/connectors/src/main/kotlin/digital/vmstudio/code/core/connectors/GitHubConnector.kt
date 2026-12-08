package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for GitHub.
 *
 * Wraps [GitHubAuthCoordinator] (1-click browser OAuth) and [GitHubRepositoryClient].
 */
@Singleton
class GitHubConnector @Inject constructor(
    private val githubClient: GitHubRepositoryClient,
    private val authCoordinator: GitHubAuthCoordinator,
    private val preferencesRepository: UserPreferencesRepository,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "github",
        name = "GitHub",
        category = ConnectorCategory.DEV_TOOLS,
        description = "VS Code-style 1-click OAuth to clone repos, run GitHub Actions, and sync project sources.",
        capabilities = setOf(ConnectorCapability.LIST_FILES, ConnectorCapability.READ_FILE, ConnectorCapability.TEST_CONNECTION),
        requiresConfiguration = true,
        configFields = emptyList(),
        primaryOAuthLabel = "Continue with GitHub",
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val next = if (githubClient.hasToken()) {
            ConnectorStatus.CONNECTED
        } else {
            ConnectorStatus.NOT_CONFIGURED
        }
        cachedStatus = next
        return next
    }

    override suspend fun currentFieldValues(): Map<String, String> {
        val username = preferencesRepository.preferences.first().githubUsername
        return if (!username.isNullOrBlank()) mapOf("username" to username) else emptyMap()
    }

    override suspend fun startOneClickOAuth(openUrl: (String) -> Unit): ConnectorResult {
        cachedStatus = ConnectorStatus.CONNECTING
        authCoordinator.startOneClickSignIn(
            openUrl = openUrl,
            onSignedIn = { cachedStatus = ConnectorStatus.CONNECTED },
        )
        return ConnectorResult(
            success = true,
            message = "Approve authorization in your browser (code pre-filled)…",
        )
    }

    override suspend fun testConnection(): ConnectorResult {
        if (!githubClient.hasToken()) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(false, null, "Not signed in to GitHub. Tap Continue with GitHub.")
        }
        return when (val res = authCoordinator.refreshRepositories(forceRefresh = true)) {
            is VmResult.Success -> {
                cachedStatus = ConnectorStatus.CONNECTED
                val user = preferencesRepository.preferences.first().githubUsername
                val prefix = user?.let { "@$it · " }.orEmpty()
                ConnectorResult(true, "${prefix}${res.value.size} repositories accessible")
            }
            is VmResult.Failure -> {
                val disconnected = !githubClient.hasToken()
                cachedStatus = if (disconnected) ConnectorStatus.NOT_CONFIGURED else ConnectorStatus.ERROR
                ConnectorResult(false, null, res.error.displayText())
            }
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult =
        ConnectorResult(false, null, "Manual token entry is disabled. Tap 'Continue with GitHub' to sign in via OAuth.")

    override suspend fun disconnect(): ConnectorResult {
        authCoordinator.signOut()
        githubClient.clearToken()
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "GitHub disconnected")
    }
}
