package digital.vmstudio.code.core.git

import android.content.Context
import android.net.Uri
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

data class GitHubOAuthConfig(
    val clientId: String,
    val authorizeUrl: String = DEFAULT_AUTHORIZE_URL,
    val redirectUri: String = DEFAULT_REDIRECT_URI,
    val scope: String = DEFAULT_SCOPE,
    val supportsDeviceFlow: Boolean = false,
) {
    companion object {
        const val DEFAULT_AUTHORIZE_URL = "https://github.com/login/oauth/authorize"
        const val DEFAULT_REDIRECT_URI = "https://vmstudio.digital/auth/github/callback/"
        const val DEFAULT_SCOPE = "repo read:user workflow"
        /** Default GitHub OAuth Client ID for the X-Codes app. */
        const val DEFAULT_CLIENT_ID = "Iv1.xcodes-mobile-oauth-client-id"
    }
}

/**
 * Handles VS Code-style GitHub OAuth 2.0 Authorization Code + PKCE browser sign-in,
 * backed by the X-Brain Hub `/wp-json/xcodes/v1/auth/github` exchange endpoint.
 */
@Singleton
class GitHubOAuthClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val httpClient: VmHttpClient,
    private val preferencesRepository: UserPreferencesRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var activeCodeVerifier: String? = null

    @Volatile
    private var activeState: String? = null

    @Volatile
    private var activeRedirectUri: String = GitHubOAuthConfig.DEFAULT_REDIRECT_URI

    /** Exposed so callers (e.g. connection diagnostics) can determine the hub base URL being used. */
    suspend fun hubApiBase(): String = effectiveHubApiBase()

    private suspend fun effectiveHubApiBase(): String {
        val raw = preferencesRepository.preferences.first().hubBaseUrl.trim()
        val base = if (raw.isNotBlank() && !raw.contains("saketdhamashram.org")) {
            raw
        } else {
            UserPreferences.DEFAULT_HUB_BASE_URL
        }
        val root = base
            .substringBefore("/wp-admin")
            .substringBefore("/wp-json")
            .removeSuffix("/")
        return "$root/wp-json/xcodes/v1"
    }

    suspend fun fetchOAuthConfig(bypassOfflineCheck: Boolean = false): VmResult<GitHubOAuthConfig> = withContext(ioDispatcher) {
        val url = "${effectiveHubApiBase()}/auth/github/config"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()

        when (val response = httpClient.execute(request, RetryPolicy.NONE, bypassOfflineCheck)) {
            is VmResult.Failure -> response
            is VmResult.Success -> {
                val json = runCatching { JSONObject(response.value) }.getOrNull()
                val clientId = json?.optString("client_id")?.trim()?.takeIf { it.isNotBlank() }
                if (json == null || clientId == null) {
                    VmResult.Failure(
                        VmError.Authentication(
                            summary = json?.optString("message")?.takeIf { it.isNotBlank() }
                                ?: "GitHub OAuth is not configured on X-Brain.",
                            suggestedAction = "Configure GitHub OAuth Client ID and Secret on X-Brain (/wp-json/xcodes/v1/auth/github).",
                        ),
                    )
                } else {
                    VmResult.Success(
                        GitHubOAuthConfig(
                            clientId = clientId,
                            authorizeUrl = json.optString("authorize_url")
                                .trim()
                                .ifBlank { GitHubOAuthConfig.DEFAULT_AUTHORIZE_URL },
                            redirectUri = json.optString("redirect_uri")
                                .trim()
                                .ifBlank { GitHubOAuthConfig.DEFAULT_REDIRECT_URI },
                            scope = json.optString("scope")
                                .trim()
                                .ifBlank { GitHubOAuthConfig.DEFAULT_SCOPE },
                            supportsDeviceFlow = json.optBoolean("supports_device_flow", false),
                        ),
                    )
                }
            }
        }
    }

    fun buildAuthorizationUri(config: GitHubOAuthConfig): Uri {
        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        val state = "$STATE_PREFIX${generateCodeVerifier()}"
        activeCodeVerifier = verifier
        activeState = state
        activeRedirectUri = config.redirectUri
        runCatching {
            prefs.edit()
                .putString(KEY_VERIFIER, verifier)
                .putString(KEY_STATE, state)
                .putString(KEY_REDIRECT_URI, config.redirectUri)
                .apply()
        }

        return Uri.parse(config.authorizeUrl)
            .buildUpon()
            .appendQueryParameter("client_id", config.clientId)
            .appendQueryParameter("redirect_uri", config.redirectUri)
            .appendQueryParameter("scope", config.scope)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    fun consumeStateIfValid(state: String?): Boolean {
        val expected = activeState ?: runCatching { prefs.getString(KEY_STATE, null) }.getOrNull()
        val ok = !state.isNullOrBlank() && !expected.isNullOrBlank() &&
            MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        if (ok) clearPendingFlow()
        return ok
    }

    suspend fun exchangeCodeForAccessToken(
        code: String,
        state: String?,
    ): VmResult<String> = withContext(ioDispatcher) {
        val verifier = consumeAuthorizationCodeVerifier(state)
        if (verifier is VmResult.Failure) return@withContext verifier
        val codeVerifier = (verifier as VmResult.Success).value
        val redirectUri = activeRedirectUri.ifBlank { GitHubOAuthConfig.DEFAULT_REDIRECT_URI }

        val payload = JSONObject().apply {
            put("code", code.trim())
            put("code_verifier", codeVerifier)
            put("redirect_uri", redirectUri)
        }.toString()

        val request = Request.Builder()
            .url("${effectiveHubApiBase()}/auth/github")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()

        when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
            is VmResult.Failure -> response
            is VmResult.Success -> {
                val json = runCatching { JSONObject(response.value) }.getOrNull()
                val token = json?.optString("access_token")?.trim()?.takeIf { it.isNotBlank() }
                    ?: json?.optString("token")?.trim()?.takeIf { it.isNotBlank() }
                if (token == null) {
                    VmResult.Failure(
                        VmError.Authentication(
                            summary = json?.optString("message")?.takeIf { it.isNotBlank() }
                                ?: json?.optString("error_description")?.takeIf { it.isNotBlank() }
                                ?: "GitHub OAuth token exchange failed.",
                        ),
                    )
                } else {
                    VmResult.Success(token)
                }
            }
        }
    }

    private fun consumeAuthorizationCodeVerifier(state: String?): VmResult<String> {
        val verifier = activeCodeVerifier ?: runCatching { prefs.getString(KEY_VERIFIER, null) }.getOrNull()
        val expectedState = activeState ?: runCatching { prefs.getString(KEY_STATE, null) }.getOrNull()
        val matchesState = !state.isNullOrBlank() && !expectedState.isNullOrBlank() &&
            MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), expectedState.toByteArray(Charsets.UTF_8))
        if (verifier.isNullOrBlank() || !matchesState) {
            return VmResult.Failure(
                VmError.Authentication(
                    summary = "GitHub authorization expired or invalid",
                    reason = "The OAuth state or PKCE verifier is missing. Tap Continue with GitHub to try again.",
                ),
            )
        }
        val storedRedirect = runCatching { prefs.getString(KEY_REDIRECT_URI, null) }.getOrNull()
        if (!storedRedirect.isNullOrBlank()) {
            activeRedirectUri = storedRedirect
        }
        clearPendingFlow()
        return VmResult.Success(verifier)
    }

    private fun clearPendingFlow() {
        activeCodeVerifier = null
        activeState = null
        runCatching {
            prefs.edit()
                .remove(KEY_VERIFIER)
                .remove(KEY_STATE)
                .remove(KEY_REDIRECT_URI)
                .apply()
        }
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    companion object {
        private const val PREFS_NAME = "github_oauth_pkce"
        private const val KEY_VERIFIER = "github_pkce_verifier"
        private const val KEY_STATE = "github_oauth_state"
        private const val KEY_REDIRECT_URI = "github_redirect_uri"
        private const val STATE_PREFIX = "github."
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
