package digital.vmstudio.code.core.git

import digital.vmstudio.code.core.common.dispatcher.MainDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class GitHubAuthState(
    val isConnected: Boolean = false,
    val isAuthenticating: Boolean = false,
    val isSyncingRepos: Boolean = false,
    val username: String? = null,
    val repositories: List<GitHubRepository> = emptyList(),
    val pendingDeviceAuth: GitHubDeviceAuth? = null,
    val statusMessage: String? = null,
    val error: VmError? = null,
)

/**
 * Single process-wide coordinator for 1-click GitHub OAuth sign-in, session state,
 * `@username` synchronization, and repository caching across all screens.
 */
@Singleton
class GitHubAuthCoordinator @Inject constructor(
    private val githubClient: GitHubRepositoryClient,
    private val preferences: UserPreferencesRepository,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var authPollingJob: Job? = null
    @Volatile
    private var pendingDeepLinkState: String? = null

    private val _state = MutableStateFlow(GitHubAuthState())
    val state: StateFlow<GitHubAuthState> = _state.asStateFlow()

    init {
        scope.launch {
            preferences.preferences.collectLatest { prefs ->
                val connected = prefs.githubTokenCredentialId != null
                _state.update { current ->
                    current.copy(
                        isConnected = connected,
                        username = if (connected) prefs.githubUsername ?: current.username else null,
                        repositories = if (connected) current.repositories else emptyList(),
                    )
                }
            }
        }
    }

    /**
     * Initiates a 1-click GitHub browser OAuth authorization (with `user_code` pre-filled in URL)
     * and polls in singleton coordinator scope until GitHub approves or the flow is cancelled.
     */
    fun startOneClickSignIn(
        openUrl: (String) -> Unit,
        onSignedIn: (() -> Unit)? = null,
    ) {
        authPollingJob?.cancel()
        pendingDeepLinkState = java.util.UUID.randomUUID().toString()
        authPollingJob = scope.launch {
            _state.update {
                it.copy(
                    isAuthenticating = true,
                    pendingDeviceAuth = null,
                    error = null,
                    statusMessage = "Connecting to GitHub…",
                )
            }
            when (val codeResult = githubClient.requestDeviceCode()) {
                is VmResult.Failure -> {
                    _state.update {
                        it.copy(
                            isAuthenticating = false,
                            error = codeResult.error,
                            statusMessage = codeResult.error.summary,
                        )
                    }
                }
                is VmResult.Success -> {
                    val auth = codeResult.value
                    _state.update {
                        it.copy(
                            pendingDeviceAuth = auth,
                            statusMessage = "Approve authorization in your browser (code ${auth.userCode} pre-filled)…",
                        )
                    }
                    withContext(mainDispatcher) {
                        openUrl(auth.verificationUrlWithCode)
                    }
                    pollUntilComplete(auth, onSignedIn)
                }
            }
        }
    }

    private suspend fun pollUntilComplete(
        auth: GitHubDeviceAuth,
        onSignedIn: (() -> Unit)?,
    ) {
        val deadlineMillis = System.currentTimeMillis() + auth.expiresInSeconds * 1000L
        var intervalMs = maxOf(auth.intervalSeconds, 5) * 1000L
        while (System.currentTimeMillis() < deadlineMillis) {
            delay(intervalMs)
            when (val pollResult = githubClient.pollDeviceToken(deviceCode = auth.deviceCode)) {
                is VmResult.Failure -> {
                    _state.update {
                        it.copy(
                            isAuthenticating = false,
                            pendingDeviceAuth = null,
                            error = pollResult.error,
                            statusMessage = pollResult.error.summary,
                        )
                    }
                    return
                }
                is VmResult.Success -> when (val outcome = pollResult.value) {
                    is GitHubDevicePollResult.Pending -> Unit
                    is GitHubDevicePollResult.SlowDown -> {
                        val serverIntervalMs = (outcome.intervalSeconds ?: 0) * 1000L
                        intervalMs = maxOf(intervalMs + 5_000L, serverIntervalMs)
                    }
                    is GitHubDevicePollResult.Error -> {
                        val err = VmError.Network(
                            summary = "GitHub authorization did not complete",
                            reason = outcome.message,
                        )
                        _state.update {
                            it.copy(
                                isAuthenticating = false,
                                pendingDeviceAuth = null,
                                error = err,
                                statusMessage = outcome.message,
                            )
                        }
                        return
                    }
                    is GitHubDevicePollResult.Success -> {
                        when (val saveRes = githubClient.saveToken(outcome.accessToken)) {
                            is VmResult.Failure -> {
                                _state.update {
                                    it.copy(
                                        isAuthenticating = false,
                                        pendingDeviceAuth = null,
                                        error = saveRes.error,
                                        statusMessage = saveRes.error.summary,
                                    )
                                }
                                return
                            }
                            is VmResult.Success -> {
                                _state.update {
                                    it.copy(
                                        isConnected = true,
                                        isAuthenticating = false,
                                        pendingDeviceAuth = null,
                                    )
                                }
                                refreshRepositories(forceRefresh = true)
                                onSignedIn?.let { cb ->
                                    withContext(mainDispatcher) { cb() }
                                }
                                return
                            }
                        }
                    }
                }
            }
        }
        _state.update {
            it.copy(
                isAuthenticating = false,
                pendingDeviceAuth = null,
                error = VmError.Network(summary = "GitHub sign-in timed out. Tap Continue with GitHub to try again."),
                statusMessage = "Authorization code expired. Try again.",
            )
        }
    }

    /**
     * Completes sign-in from a `vmstudio://auth/github` browser callback if an external OAuth
     * redirect returns an access token or error directly.
     */
    fun handleDeepLinkCallback(
        accessToken: String?,
        errorMessage: String?,
        state: String? = null,
        onSignedIn: (() -> Unit)? = null,
    ) {
        scope.launch {
            val expectedState = pendingDeepLinkState
            val stateMatches = !expectedState.isNullOrBlank() && !state.isNullOrBlank() &&
                java.security.MessageDigest.isEqual(
                    expectedState.toByteArray(Charsets.UTF_8),
                    state.toByteArray(Charsets.UTF_8),
                )
            if (!stateMatches) {
                val err = VmError.Authentication(
                    summary = "GitHub authorization rejected (invalid OAuth state)",
                    reason = "Start sign-in from inside X-Codes.",
                )
                _state.update {
                    it.copy(
                        isAuthenticating = false,
                        pendingDeviceAuth = null,
                        error = err,
                        statusMessage = err.summary,
                    )
                }
                return@launch
            }
            pendingDeepLinkState = null
            authPollingJob?.cancel()
            if (!errorMessage.isNullOrBlank()) {
                val err = VmError.Network(summary = "GitHub authorization failed", reason = errorMessage)
                _state.update {
                    it.copy(
                        isAuthenticating = false,
                        pendingDeviceAuth = null,
                        error = err,
                        statusMessage = errorMessage,
                    )
                }
                return@launch
            }
            val cleaned = accessToken?.trim().orEmpty()
            if (cleaned.isBlank()) return@launch
            when (val saved = githubClient.saveToken(cleaned)) {
                is VmResult.Failure -> {
                    _state.update {
                        it.copy(
                            isAuthenticating = false,
                            pendingDeviceAuth = null,
                            error = saved.error,
                            statusMessage = saved.error.summary,
                        )
                    }
                }
                is VmResult.Success -> {
                    _state.update {
                        it.copy(
                            isConnected = true,
                            isAuthenticating = false,
                            pendingDeviceAuth = null,
                        )
                    }
                    refreshRepositories(forceRefresh = true)
                    onSignedIn?.let { cb ->
                        withContext(mainDispatcher) { cb() }
                    }
                }
            }
        }
    }

    fun cancelSignIn() {
        authPollingJob?.cancel()
        authPollingJob = null
        _state.update {
            it.copy(
                isAuthenticating = false,
                pendingDeviceAuth = null,
                statusMessage = null,
            )
        }
    }

    suspend fun refreshRepositories(forceRefresh: Boolean = true): VmResult<List<GitHubRepository>> {
        if (!githubClient.hasToken()) {
            _state.update {
                it.copy(
                    isConnected = false,
                    isSyncingRepos = false,
                    username = null,
                    repositories = emptyList(),
                )
            }
            return VmResult.Success(emptyList())
        }
        _state.update { it.copy(isSyncingRepos = true, error = null) }
        return try {
            val username = (githubClient.refreshUsername() as? VmResult.Success)?.value
                ?: _state.value.username
            when (val result = githubClient.repositories(forceRefresh)) {
                is VmResult.Success -> {
                    val userBadge = username?.let { "@$it · " }.orEmpty()
                    _state.update {
                        it.copy(
                            isConnected = true,
                            isSyncingRepos = false,
                            username = username,
                            repositories = result.value,
                            statusMessage = "${userBadge}${result.value.size} repositories synced",
                            error = null,
                        )
                    }
                    result
                }
                is VmResult.Failure -> {
                    val isAuthInvalid = result.error is VmError.Authentication ||
                        result.error.summary.contains("authentication required", ignoreCase = true) ||
                        result.error.summary.contains("401", ignoreCase = true) ||
                        result.error.summary.contains("bad credentials", ignoreCase = true) ||
                        result.error.summary.contains("not connected", ignoreCase = true)
                    if (isAuthInvalid) {
                        runCatching { githubClient.clearToken() }
                        _state.update {
                            it.copy(
                                isConnected = false,
                                isSyncingRepos = false,
                                username = null,
                                repositories = emptyList(),
                                error = result.error,
                                statusMessage = "GitHub session expired or missing. Tap Continue with GitHub to reconnect.",
                            )
                        }
                    } else {
                        _state.update {
                            it.copy(
                                isSyncingRepos = false,
                                username = username,
                                error = result.error,
                                statusMessage = result.error.summary,
                            )
                        }
                    }
                    result
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            val err = VmError.Network(
                summary = "Could not load GitHub repositories",
                reason = e.message,
            )
            _state.update {
                it.copy(
                    isSyncingRepos = false,
                    error = err,
                    statusMessage = err.summary,
                )
            }
            VmResult.Failure(err)
        }
    }

    fun signOut(onComplete: (() -> Unit)? = null) {
        authPollingJob?.cancel()
        authPollingJob = null
        scope.launch {
            githubClient.clearToken()
            _state.update {
                GitHubAuthState(
                    isConnected = false,
                    statusMessage = "Signed out of GitHub",
                )
            }
            onComplete?.let { cb ->
                withContext(mainDispatcher) { cb() }
            }
        }
    }
}
