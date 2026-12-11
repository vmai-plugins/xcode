package digital.vmstudio.code.ui.auth

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.google.GoogleDriveOAuthState
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubAuthState
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import digital.vmstudio.code.core.security.store.HubCredentialManager
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val preferencesRepository: UserPreferencesRepository,
    private val googleAuthClient: digital.vmstudio.code.core.connectors.google.GoogleAuthClient,
    private val projectHubClient: digital.vmstudio.code.core.project.VmProjectHubClient,
    private val credentialStore: SecureCredentialStore,
    private val hubCredentialManager: HubCredentialManager,
    private val driveOAuthState: GoogleDriveOAuthState,
    private val gitHubAuthCoordinator: GitHubAuthCoordinator,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()
    val githubAuthState: StateFlow<GitHubAuthState> = gitHubAuthCoordinator.state

    /**
     * Initiates 1-click GitHub OAuth sign-in via Chrome Custom Tabs (`?user_code=` pre-filled).
     */
    fun signInWithGitHub(context: Context) {
        if (_uiState.value.isLoading || gitHubAuthCoordinator.state.value.isAuthenticating) return
        _uiState.value = _uiState.value.copy(error = null)
        gitHubAuthCoordinator.startOneClickSignIn(
            openUrl = { url ->
                openOAuthBrowser(context, url) { err ->
                    _uiState.value = _uiState.value.copy(error = err)
                }
            },
            onSignedIn = {
                viewModelScope.launch { completeGitHubAppSignIn() }
            },
        )
    }

    fun cancelGitHubSignIn() {
        gitHubAuthCoordinator.cancelSignIn()
    }

    fun handleGitHubDeepLink(token: String?, error: String?, state: String? = null, code: String? = null) {
        if (!error.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(isLoading = false, error = "GitHub authorization failed: $error")
        }
        gitHubAuthCoordinator.handleDeepLinkCallback(
            accessToken = token,
            errorMessage = error,
            state = state,
            code = code,
        ) {
            viewModelScope.launch { completeGitHubAppSignIn() }
        }
    }

    private suspend fun completeGitHubAppSignIn() {
        val username = gitHubAuthCoordinator.state.value.username?.takeIf { it.isNotBlank() }
        val display = username?.let { "@$it" } ?: "GitHub Developer"
        val email = username?.let { "$it@users.noreply.github.com" } ?: "github-user@vmstudio.digital"
        preferencesRepository.setUserProfile(
            email = email,
            name = display,
            avatarUrl = username?.let { "https://github.com/$it.png" },
            idToken = null,
        )
        preferencesRepository.setHasSignedIn(true)
        _uiState.value = _uiState.value.copy(isLoading = false, error = null, isSignedIn = true)
    }

    /**
     * Initiates Google Sign-In via Chrome Custom Tabs / external browser with PKCE.
     * Avoids native Play Services SHA-1 fingerprint developer errors and works across all Android devices.
     */
    fun signInWithGoogleBrowser(context: Context) {
        if (_uiState.value.isLoading) return
        _uiState.value = _uiState.value.copy(isLoading = true, error = null)

        val uri = googleAuthClient.buildAuthorizationUri()
        openOAuthBrowser(context, uri.toString()) { message ->
            _uiState.value = _uiState.value.copy(isLoading = false, error = message)
        }
        if (_uiState.value.error == null) {
            _uiState.value = _uiState.value.copy(isLoading = false)
        }
    }

    fun handleGoogleAuthCode(code: String, state: String? = null) {
        if (googleAuthClient.isDriveAuthorizationState(state)) {
            handleGoogleDriveAuthCode(code, state)
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            when (val verifier = googleAuthClient.consumeAuthorizationCodeVerifier(state)) {
                is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                    when (val result = projectHubClient.exchangeGoogleAuthorizationCode(code, verifier.value)) {
                        is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                            val sessionSecret = Secret.of(result.value.accessToken)
                            try {
                                when (
                                    val stored = credentialStore.put(
                                        type = SecretType.OAUTH_ACCESS_TOKEN,
                                        label = "VM Project Hub session",
                                        secret = sessionSecret,
                                    )
                                ) {
                                    is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                                        val previousId = preferencesRepository.preferences.first()
                                            .hubUserTokenCredentialId
                                        preferencesRepository.setHubUserTokenCredential(stored.value.id)
                                        preferencesRepository.setUserProfile(
                                            email = result.value.email,
                                            name = result.value.name.ifBlank {
                                                result.value.email.substringBefore('@')
                                            },
                                            avatarUrl = result.value.avatarUrl,
                                        )
                                        preferencesRepository.setHasSignedIn(true)
                                        when (val legacyCleanup = hubCredentialManager.clear()) {
                                            is digital.vmstudio.code.core.common.result.VmResult.Success -> Unit
                                            is digital.vmstudio.code.core.common.result.VmResult.Failure ->
                                                Log.w(TAG, "Legacy Hub key cleanup failed: ${legacyCleanup.error.summary}")
                                        }
                                        if (previousId != null && previousId != stored.value.id) {
                                            when (val deleted = credentialStore.delete(previousId)) {
                                                is digital.vmstudio.code.core.common.result.VmResult.Success -> Unit
                                                is digital.vmstudio.code.core.common.result.VmResult.Failure ->
                                                    Log.w(TAG, "Old Hub session cleanup failed: ${deleted.error.summary}")
                                            }
                                        }
                                        _uiState.value = _uiState.value.copy(
                                            isLoading = false,
                                            error = null,
                                            isSignedIn = true,
                                        )
                                        viewModelScope.launch {
                                            val syncResult = runCatching {
                                                when (val accountSync = projectHubClient.syncHubCredentialsAndVps()) {
                                                    is digital.vmstudio.code.core.common.result.VmResult.Failure ->
                                                        "X-Brain sync is pending: ${accountSync.error.summary}"
                                                    is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                                                        when (val projects = projectHubClient.syncUniversalProjects()) {
                                                            is digital.vmstudio.code.core.common.result.VmResult.Failure ->
                                                                "X-Brain account connected, but projects could not sync: ${projects.error.summary}"
                                                            is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                                                                when (val chats = projectHubClient.syncAllChatsFromServer(force = true)) {
                                                                    is digital.vmstudio.code.core.common.result.VmResult.Failure ->
                                                                        "X-Brain account and projects connected; chat sync is pending: ${chats.error.summary}"
                                                                    is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                                                                        when (val uploaded = projectHubClient.syncAllChatsToServer()) {
                                                                            is digital.vmstudio.code.core.common.result.VmResult.Failure ->
                                                                                "X-Brain account connected; local chats could not upload: ${uploaded.error.summary}"
                                                                            is digital.vmstudio.code.core.common.result.VmResult.Success -> null
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }.getOrElse { exception ->
                                                "Signed in, but X-Brain sync is pending: ${exception.localizedMessage ?: "temporary connection issue"}"
                                            }
                                            if (syncResult != null) {
                                                _uiState.value = _uiState.value.copy(error = syncResult)
                                                Log.w(TAG, syncResult)
                                            }
                                        }
                                    }
                                    is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                                        Log.e(TAG, "Could not securely store the VM Project Hub session: ${stored.error.summary}")
                                        _uiState.value = _uiState.value.copy(
                                            isLoading = false,
                                            error = "Google signed in, but the Hub session could not be stored securely.",
                                        )
                                    }
                                }
                            } finally {
                                sessionSecret.wipe()
                            }
                        }
                        is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                            Log.e(TAG, "Google account sign-in failed: ${result.error.summary}")
                            _uiState.value = _uiState.value.copy(
                                isLoading = false,
                                error = "Google sign-in failed: ${result.error.summary}",
                            )
                        }
                    }
                }
                is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                    Log.e(TAG, "Google OAuth state validation failed: ${verifier.error.summary}")
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        error = "Google sign-in failed: ${verifier.error.summary}",
                    )
                }
            }
        }
    }

    fun handleGoogleAuthError(error: String, state: String?) {
        val message = when (error) {
            "access_denied" -> "Google authorization was cancelled."
            else -> "Google authorization failed: ${error.take(120)}"
        }
        if (googleAuthClient.isDriveAuthorizationState(state)) {
            driveOAuthState.updateStatus(message)
        } else {
            _uiState.value = _uiState.value.copy(isLoading = false, error = message)
        }
    }

    private fun handleGoogleDriveAuthCode(code: String, state: String?) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            driveOAuthState.updateStatus("Completing Google Workspace authorization…")
            try {
                when (val result = googleAuthClient.exchangeCodeForWorkspaceSession(code, state)) {
                    is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                        val session = result.value
                        val tokenSecret = Secret.of(session.refreshToken ?: session.accessToken)
                        try {
                            val secretType = if (session.refreshToken != null) SecretType.OAUTH_REFRESH_TOKEN else SecretType.OAUTH_ACCESS_TOKEN
                            when (val stored = credentialStore.put(type = secretType, label = "Google Workspace token", secret = tokenSecret)) {
                                is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                                    val previous = preferencesRepository.preferences.first()
                                    if (session.refreshToken != null) {
                                        preferencesRepository.setGoogleDriveRefreshTokenCredential(stored.value.id)
                                        preferencesRepository.setGoogleDriveTokenCredential(null)
                                    } else {
                                        preferencesRepository.setGoogleDriveRefreshTokenCredential(null)
                                        preferencesRepository.setGoogleDriveTokenCredential(stored.value.id)
                                    }
                                    listOfNotNull(
                                        previous.googleDriveRefreshTokenCredentialId,
                                        previous.googleDriveTokenCredentialId,
                                    ).distinct().filter { it != stored.value.id }.forEach { previousId ->
                                        runCatching { credentialStore.delete(previousId) }
                                    }
                                    // Workspace OAuth grants Drive/Sheets access; it does not create
                                    // the separate VM Project Hub session used for account sync.
                                    _uiState.value = _uiState.value.copy(isLoading = false, error = null)
                                    driveOAuthState.updateStatus("Google sign-in complete. Run Test connection to verify Drive access.")
                                }
                                is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                                    _uiState.value = _uiState.value.copy(
                                        isLoading = false,
                                        error = "Google authorization succeeded, but the token could not be stored: ${stored.error.summary}",
                                    )
                                    driveOAuthState.updateStatus(
                                        "Google Workspace authorization succeeded, but token storage failed: ${stored.error.summary}",
                                    )
                                }
                            }
                        } finally {
                            tokenSecret.wipe()
                        }
                    }
                    is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                        _uiState.value = _uiState.value.copy(isLoading = false, error = result.error.summary)
                        driveOAuthState.updateStatus("Google Workspace connection failed: ${result.error.summary}")
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                Log.e(TAG, "Google Workspace authorization failed", exception)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = "Google connection failed: ${exception.localizedMessage ?: "Unexpected error"}",
                )
                driveOAuthState.updateStatus(
                    "Google Workspace connection failed: ${exception.localizedMessage ?: "Unexpected error"}",
                )
            }
        }
    }

    fun signInWithToken(input: String) {
        val token = input.trim()
        if (token.isBlank() || _uiState.value.isLoading) return
        _uiState.value = _uiState.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            val result = when (val checked = projectHubClient.testHubKey(token)) {
                is VmResult.Failure -> checked
                is VmResult.Success -> hubCredentialManager.store(token)
            }
            when (result) {
                is VmResult.Failure -> _uiState.value = _uiState.value.copy(isLoading = false, error = result.error.summary)
                is VmResult.Success -> {
                    preferencesRepository.setHasSignedIn(true)
                    _uiState.value = _uiState.value.copy(isLoading = false, isSignedIn = true)
                }
            }
        }
    }

    fun skipSignIn(onSignedIn: () -> Unit) {
        viewModelScope.launch {
            preferencesRepository.setUserProfile(
                email = "Guest User",
                name = "Guest Developer",
                avatarUrl = null,
                idToken = null,
            )
            preferencesRepository.setHasSignedIn(true)
            _uiState.value = _uiState.value.copy(isLoading = false, error = null)
            onSignedIn()
        }
    }

    private companion object {
        const val TAG = "AuthViewModel"
    }
}

data class AuthUiState(
    val isLoading: Boolean = false,
    val error: String? = null,
    val isSignedIn: Boolean = false,
)
