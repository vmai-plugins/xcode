package digital.vmstudio.code.core.git

import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

data class GitHubAuthState(
    val isConnected: Boolean = false,
    val isAuthenticating: Boolean = false,
    val isSyncingRepos: Boolean = false,
    val username: String? = null,
    val repositories: List<GitHubRepository> = emptyList(),
    val repositoriesIncomplete: Boolean = false,
    val pendingDeviceAuth: GitHubDeviceAuth? = null,
    val authorizationUrl: String? = null,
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
    private val oauthClient: GitHubOAuthClient,
    private val preferences: UserPreferencesRepository,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var authPollingJob: Job? = null
    private var callbackJob: Job? = null
    private val credentialChanges = Mutex()
    @Volatile
    private var pendingDeepLinkState: String? = null
    @Volatile
    private var pendingOnSignedIn: (() -> Unit)? = null

    private val _state = MutableStateFlow(GitHubAuthState())
    val state: StateFlow<GitHubAuthState> = _state.asStateFlow()

    init {
        scope.launch {
            var previousTokenId: String? = null
            preferences.preferences.collectLatest { prefs ->
                val newTokenId = prefs.githubTokenCredentialId
                val connected = newTokenId != null
                val justPaired = connected && newTokenId != previousTokenId
                previousTokenId = newTokenId
                _state.update { current ->
                    current.copy(
                        isConnected = connected,
                        isAuthenticating = if (justPaired) false else current.isAuthenticating,
                        pendingDeviceAuth = if (justPaired) null else current.pendingDeviceAuth,
                        username = if (connected) prefs.githubUsername ?: current.username else null,
                        repositories = if (connected) current.repositories else emptyList(),
                    )
                }
            }
        }
    }

    /**
     * Initiates VS Code-style 1-click GitHub OAuth sign-in via Chrome Custom Tabs:
     * uses X-Brain OAuth Authorization Code + PKCE when configured (`/auth/github/config`),
     * with Device Flow fallback only when Device Flow is enabled for that Client ID.
     */
    @Synchronized
    fun startOneClickSignIn(
        openUrl: (String) -> Unit,
        onSignedIn: (() -> Unit)? = null,
    ) {
        authPollingJob?.cancel()
        callbackJob?.cancel()
        oauthClient.clearPendingFlow()
        pendingOnSignedIn = onSignedIn
        pendingDeepLinkState = java.util.UUID.randomUUID().toString()
        authPollingJob = scope.launch {
            _state.update {
                it.copy(
                    isAuthenticating = true,
                    pendingDeviceAuth = null,
                    error = null,
                    authorizationUrl = null,
                    statusMessage = "Opening GitHub sign-in…",
                )
            }
            when (val codeResult = githubClient.requestDeviceCode()) {
                is VmResult.Success -> {
                    val auth = codeResult.value
                    _state.update {
                        it.copy(
                            pendingDeviceAuth = auth,
                            authorizationUrl = auth.verificationUrlWithCode,
                            statusMessage = "Approve authorization in your browser.",
                        )
                    }
                    withContext(mainDispatcher) {
                        openUrl(auth.verificationUrlWithCode)
                    }
                    pollUntilComplete(auth, onSignedIn)
                }
                is VmResult.Failure -> {
                    when (val configResult = oauthClient.fetchOAuthConfig()) {
                        is VmResult.Success -> {
                            val config = configResult.value
                            val authUri = oauthClient.buildAuthorizationUri(config).toString()
                            _state.update {
                                it.copy(
                                    pendingDeviceAuth = null,
                                    authorizationUrl = authUri,
                                    statusMessage = "Finish authorization in your browser.",
                                )
                            }
                            withContext(mainDispatcher) {
                                openUrl(authUri)
                            }
                        }
                        is VmResult.Failure -> failSignIn(configResult.error)
                    }
                }
            }
        }
    }

    private fun failSignIn(error: VmError) {
        _state.update {
            it.copy(
                isAuthenticating = false,
                pendingDeviceAuth = null,
                error = error,
                statusMessage = error.summary,
            )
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
                        when (val saveRes = credentialChanges.withLock { githubClient.saveToken(outcome.accessToken) }) {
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
     * Completes sign-in from a `vmstudio://auth/github` browser OAuth callback (`code` + `state`, or direct `token`).
     */
    @Synchronized
    fun handleDeepLinkCallback(
        accessToken: String?,
        errorMessage: String?,
        state: String? = null,
        code: String? = null,
        onSignedIn: (() -> Unit)? = null,
    ) {
        if (callbackJob?.isActive == true) return
        callbackJob = scope.launch {
            val cleanedCode = code?.trim().orEmpty()
            if (!errorMessage.isNullOrBlank()) {
                if (!oauthClient.consumeStateIfValid(state)) return@launch
                pendingDeepLinkState = null
                authPollingJob?.cancel()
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
            if (cleanedCode.isNotBlank()) {
                authPollingJob?.cancel()
                pendingDeepLinkState = null
                _state.update { it.copy(isAuthenticating = true, authorizationUrl = null, statusMessage = "Completing GitHub sign-in…") }
                when (val tokenRes = oauthClient.exchangeCodeForAccessToken(cleanedCode, state)) {
                    is VmResult.Failure -> failSignIn(tokenRes.error)
                    is VmResult.Success -> finalizeGitHubToken(tokenRes.value, onSignedIn ?: pendingOnSignedIn)
                }
                return@launch
            }

            val expectedState = pendingDeepLinkState
            val legacyMatches = !expectedState.isNullOrBlank() && !state.isNullOrBlank() &&
                java.security.MessageDigest.isEqual(
                    expectedState.toByteArray(Charsets.UTF_8),
                    state.toByteArray(Charsets.UTF_8),
                )
            val pkceMatches = oauthClient.consumeStateIfValid(state)
            if (!legacyMatches && !pkceMatches) {
                val err = VmError.Authentication(
                    summary = "GitHub authorization rejected (invalid OAuth state)",
                    reason = "Start sign-in from inside X-Codes.",
                )
                failSignIn(err)
                return@launch
            }
            pendingDeepLinkState = null
            authPollingJob?.cancel()
            val cleaned = accessToken?.trim().orEmpty()
            if (cleaned.isBlank()) return@launch
            finalizeGitHubToken(cleaned, onSignedIn ?: pendingOnSignedIn)
        }
    }

    private suspend fun finalizeGitHubToken(
        token: String,
        onSignedIn: (() -> Unit)?,
    ) {
        when (val saved = credentialChanges.withLock { githubClient.saveToken(token) }) {
            is VmResult.Failure -> failSignIn(saved.error)
            is VmResult.Success -> {
                pendingOnSignedIn = null
                _state.update {
                    it.copy(
                        isConnected = true,
                        isAuthenticating = false,
                        pendingDeviceAuth = null,
                        error = null,
                    )
                }
                refreshRepositories(forceRefresh = true)
                onSignedIn?.let { cb ->
                    withContext(mainDispatcher) { cb() }
                }
            }
        }
    }

    @Synchronized
    fun cancelSignIn() {
        callbackJob?.cancel()
        authPollingJob?.cancel()
        authPollingJob = null
        pendingOnSignedIn = null
        pendingDeepLinkState = null
        oauthClient.clearPendingFlow()
        _state.update {
            it.copy(
                isAuthenticating = false,
                pendingDeviceAuth = null,
                authorizationUrl = null,
                statusMessage = null,
                error = null,
            )
        }
    }

    suspend fun refreshRepositories(forceRefresh: Boolean = true): VmResult<List<GitHubRepository>> =
        credentialChanges.withLock { refreshCurrentAccount(forceRefresh) }

    private suspend fun refreshCurrentAccount(forceRefresh: Boolean): VmResult<List<GitHubRepository>> {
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
            var incomplete = false
            when (val result = githubClient.repositories(forceRefresh) { incomplete = true }) {
                is VmResult.Success -> {
                    val userBadge = username?.let { "@$it · " }.orEmpty()
                    _state.update {
                        it.copy(
                            isConnected = true,
                            isSyncingRepos = false,
                            username = username,
                            repositories = result.value,
                            repositoriesIncomplete = incomplete,
                            statusMessage = if (incomplete) "Repository results are incomplete" else "${userBadge}${result.value.size} repositories synced",
                            error = null,
                        )
                    }
                    result
                }
                is VmResult.Failure -> {
                    val error = result.error
                    val isAuthInvalid = error is VmError.Authentication ||
                        (error is VmError.Network && error.statusCode == 401)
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

    /** Diagnostics: tests each GitHub connection hop and returns which one fails and why. */
    suspend fun testGitHubConnection(bypassOfflineCheck: Boolean = false): GitHubConnectionDiagnostics {
        val checks = mutableListOf<GitHubConnectionCheck>()

        // 1. GitHub device code endpoint (Path A)
        checks.add(
            GitHubConnectionCheck(
                name = "GitHub Device Code (github.com/login/device/code)",
                url = "https://github.com/login/device/code",
                result = when (val res = githubClient.requestDeviceCode(bypassOfflineCheck = bypassOfflineCheck)) {
                    is VmResult.Success -> GitHubConnectionResult.Ok("Device flow endpoint reachable")
                    is VmResult.Failure -> GitHubConnectionResult.Failed(res.error.summary, res.error.reason)
                },
            )
        )

        // 2. Hub OAuth config endpoint (Path B fallback)
        checks.add(
            GitHubConnectionCheck(
                name = "Hub OAuth Config (${oauthClient.hubApiBase()}/auth/github/config)",
                url = "${oauthClient.hubApiBase()}/auth/github/config",
                result = when (val res = oauthClient.fetchOAuthConfig(bypassOfflineCheck = bypassOfflineCheck)) {
                    is VmResult.Success -> GitHubConnectionResult.Ok("Hub OAuth config reachable (clientId=${res.value.clientId.take(6)}…)")
                    is VmResult.Failure -> GitHubConnectionResult.Failed(res.error.summary, res.error.reason)
                },
            )
        )

        // 3. GitHub API (requires token)
        if (githubClient.hasToken()) {
            checks.add(
                GitHubConnectionCheck(
                    name = "GitHub API (api.github.com/user)",
                    url = "https://api.github.com/user",
                    result = when (val res = credentialChanges.withLock {
                        githubClient.refreshUsername(bypassOfflineCheck = bypassOfflineCheck)
                    }) {
                        is VmResult.Success -> GitHubConnectionResult.Ok("GitHub API reachable (user=${res.value ?: "unknown"})")
                        is VmResult.Failure -> GitHubConnectionResult.Failed(res.error.summary, res.error.reason)
                    },
                )
            )
        } else {
            checks.add(
                GitHubConnectionCheck(
                    name = "GitHub API (api.github.com/user)",
                    url = "https://api.github.com/user",
                    result = GitHubConnectionResult.Skipped("No token stored; skipped"),
                )
            )
        }

        return GitHubConnectionDiagnostics(checks)
    }

    suspend fun disconnect() {
        val jobs = synchronized(this) {
            listOfNotNull(authPollingJob, callbackJob).also { cancelSignIn() }
        }
        jobs.forEach { it.join() }
        credentialChanges.withLock {
            githubClient.clearToken()
            _state.value = GitHubAuthState()
        }
    }

    fun signOut(onComplete: (() -> Unit)? = null) {
        scope.launch {
            disconnect()
            onComplete?.let { cb ->
                withContext(mainDispatcher) { cb() }
            }
        }
    }
}

/** Result of a single connectivity check. */
sealed class GitHubConnectionResult {
    data class Ok(val detail: String) : GitHubConnectionResult()
    data class Failed(val summary: String, val reason: String?) : GitHubConnectionResult()
    data class Skipped(val reason: String) : GitHubConnectionResult()
}

/** One hop tested by [GitHubAuthCoordinator.testGitHubConnection]. */
data class GitHubConnectionCheck(
    val name: String,
    val url: String,
    val result: GitHubConnectionResult,
)

/** Aggregated results of all GitHub connection hops. */
data class GitHubConnectionDiagnostics(val checks: List<GitHubConnectionCheck>) {
    val allOk: Boolean get() = checks.all { it.result is GitHubConnectionResult.Ok }
    val firstFailure: GitHubConnectionCheck?
        get() = checks.firstOrNull { it.result is GitHubConnectionResult.Failed }
}
