package digital.vmstudio.code.core.security.google

import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/** Result of exchanging a Google refresh token for a fresh access token. */
data class RefreshedGoogleToken(
    val accessToken: String,
    val expiresAtMillis: Long,
)

@Serializable
private data class GoogleTokenResponse(
    val access_token: String? = null,
    val expires_in: Long? = null,
    val scope: String? = null,
    val token_type: String? = null,
    val error: String? = null,
    val error_description: String? = null,
    val refresh_token: String? = null,
)

@Serializable
private data class GoogleUserInfoResponse(
    val email: String = "",
)

@Serializable
private data class GmailProfileResponse(
    val emailAddress: String = "",
)

/**
 * Single source of truth for Google Workspace access tokens.
 *
 * Workspace OAuth stores a long-lived refresh token plus a short-lived access
 * token. Every consumer (chat history sync, Drive/Gmail connector, agent tools)
 * resolves through this manager so an expired access token is refreshed instead
 * of failing silently, refresh-token-only installations work, and a manual
 * access token remains a supported fallback.
 */
@Singleton
class GoogleWorkspaceTokenManager @Inject constructor(
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
    private val httpClient: VmHttpClient,
    private val json: Json,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val refreshMutex = Mutex()

    @Volatile
    private var cachedToken: CachedAccessToken? = null

    private data class CachedAccessToken(
        val refreshCredentialId: String,
        val accessToken: String,
        val expiresAtMillis: Long,
    )

    /** Resolves a usable Google Drive/Workspace access token, refreshing if needed. */
    suspend fun resolveDriveAccessToken(forceRefresh: Boolean = false): VmResult<String?> {
        val prefs = preferencesRepository.preferences.first()
        val refreshId = prefs.googleDriveRefreshTokenCredentialId?.takeIf { it.isNotBlank() }
        if (refreshId != null) {
            return when (val result = resolveWithRefreshToken(prefs, refreshId, forceRefresh)) {
                is VmResult.Success -> {
                    val token = result.value
                    if (!token.isNullOrBlank()) result else VmResult.Success(readStoredAccessToken(prefs))
                }
                is VmResult.Failure -> {
                    if (result.error is VmError.Authentication) {
                        result
                    } else {
                        val latest = preferencesRepository.preferences.first()
                        val fallback = readStoredAccessToken(latest)
                        if (!fallback.isNullOrBlank()) VmResult.Success(fallback) else result
                    }
                }
            }
        }
        return VmResult.Success(readStoredAccessToken(prefs))
    }

    /** Resolves a Sheets access token, falling back to the shared Workspace token. */
    suspend fun resolveSheetsAccessToken(forceRefresh: Boolean = false): VmResult<String?> {
        val prefs = preferencesRepository.preferences.first()
        val sheetsId = prefs.googleSheetsTokenCredentialId?.takeIf { it.isNotBlank() }
        if (sheetsId != null && !forceRefresh) {
            val token = readAccessCredential(sheetsId, isDriveAccessToken = false)
            if (!token.isNullOrBlank()) return VmResult.Success(token)
        }
        return resolveDriveAccessToken(forceRefresh)
    }

    /** Resolves the Workspace token for Gmail and other Google APIs. */
    suspend fun resolveWorkspaceAccessToken(forceRefresh: Boolean = false): VmResult<String?> =
        resolveDriveAccessToken(forceRefresh)

    /**
     * Exchanges [refreshToken] for a fresh access token without touching stored
     * credentials. Callers that want persistence use [resolveDriveAccessToken].
     */
    suspend fun refreshAccessToken(refreshToken: Secret): VmResult<RefreshedGoogleToken> =
        withContext(ioDispatcher) {
            val requestBody = refreshToken.useAsString { token ->
                FormBody.Builder()
                    .add("client_id", DEFAULT_CLIENT_ID)
                    .add("refresh_token", token)
                    .add("grant_type", "refresh_token")
                    .build()
            }
            executeRefreshRequest(requestBody)
        }

    /** Fetches the Google account email for [accessToken] and optionally stores it. */
    suspend fun fetchUserInfoEmail(accessToken: String, persist: Boolean = true): VmResult<String> {
        val trimmed = accessToken.trim()
        if (trimmed.isBlank()) {
            return VmResult.Failure(
                VmError.Authentication(
                    summary = "Google access token is missing",
                    suggestedAction = "Reconnect Google Workspace from Connectors.",
                    realm = REALM,
                ),
            )
        }
        val request = Request.Builder()
            .url(USERINFO_ENDPOINT)
            .header("Authorization", "Bearer $trimmed")
            .get()
            .build()
        return when (val res = httpClient.execute(request)) {
            is VmResult.Success -> {
                val email = runCatching {
                    json.decodeFromString<GoogleUserInfoResponse>(res.value).email
                }.getOrNull().orEmpty().trim().lowercase()
                if (isAccountEmail(email)) {
                    if (persist) preferencesRepository.setGoogleWorkspaceAccountEmail(email)
                    VmResult.Success(email)
                } else {
                    VmResult.Failure(
                        VmError.Network(
                            summary = "Google profile did not include an email address",
                            retryable = false,
                        ),
                    )
                }
            }
            is VmResult.Failure -> res
        }
    }

    /**
     * Verifies that [accessToken] can read the Gmail profile and returns its
     * address. Used by the connector health check so Drive and Gmail are both
     * proven before the UI claims Google Workspace is connected.
     */
    suspend fun fetchGmailProfileEmail(accessToken: String, persist: Boolean = true): VmResult<String> {
        val trimmed = accessToken.trim()
        if (trimmed.isBlank()) {
            return VmResult.Failure(
                VmError.Authentication(
                    summary = "Google access token is missing",
                    suggestedAction = "Reconnect Google Workspace from Connectors.",
                    realm = REALM,
                ),
            )
        }
        val request = Request.Builder()
            .url(GMAIL_PROFILE_ENDPOINT)
            .header("Authorization", "Bearer $trimmed")
            .get()
            .build()
        return when (val res = httpClient.execute(request)) {
            is VmResult.Success -> {
                val email = runCatching {
                    json.decodeFromString<GmailProfileResponse>(res.value).emailAddress
                }.getOrNull().orEmpty().trim().lowercase()
                if (isAccountEmail(email)) {
                    if (persist) preferencesRepository.setGoogleWorkspaceAccountEmail(email)
                    VmResult.Success(email)
                } else {
                    VmResult.Failure(
                        VmError.Network(
                            summary = "Gmail profile did not include an email address",
                            retryable = false,
                        ),
                    )
                }
            }
            is VmResult.Failure -> res
        }
    }

    private suspend fun resolveWithRefreshToken(
        prefs: UserPreferences,
        refreshId: String,
        forceRefresh: Boolean,
    ): VmResult<String?> {
        val now = System.currentTimeMillis()
        val cached = cachedToken
        if (!forceRefresh && cached != null && cached.refreshCredentialId == refreshId &&
            cached.expiresAtMillis > now + EXPIRY_SKEW_MILLIS
        ) {
            return VmResult.Success(cached.accessToken)
        }
        val storedAccess = readStoredAccessToken(prefs)
        val expiry = prefs.googleDriveTokenExpiresAtMillis
        if (!forceRefresh && !storedAccess.isNullOrBlank() && expiry > now + EXPIRY_SKEW_MILLIS) {
            cachedToken = CachedAccessToken(refreshId, storedAccess, expiry)
            return VmResult.Success(storedAccess)
        }
        return refreshMutex.withLock {
            val rechecked = cachedToken
            if (!forceRefresh && rechecked != null && rechecked.refreshCredentialId == refreshId &&
                rechecked.expiresAtMillis > System.currentTimeMillis() + EXPIRY_SKEW_MILLIS
            ) {
                return@withLock VmResult.Success(rechecked.accessToken)
            }
            val refreshSecret = when (val res = credentialStore.read(refreshId)) {
                is VmResult.Success -> res.value
                is VmResult.Failure -> {
                    if (credentialStore.reference(refreshId) is VmResult.Failure) {
                        clearInvalidRefreshCredential(refreshId, prefs)
                        return@withLock VmResult.Success(null)
                    }
                    return@withLock VmResult.Failure(res.error)
                }
            }
            val refreshed = try {
                refreshAccessToken(refreshSecret)
            } finally {
                refreshSecret.wipe()
            }
            when (refreshed) {
                is VmResult.Failure -> {
                    if (refreshed.error is VmError.Authentication) {
                        clearInvalidRefreshCredential(refreshId, prefs)
                    }
                    refreshed
                }
                is VmResult.Success -> {
                    persistRefreshedToken(prefs, refreshId, refreshed.value)
                    VmResult.Success(refreshed.value.accessToken)
                }
            }
        }
    }

    private suspend fun persistRefreshedToken(
        prefs: UserPreferences,
        refreshId: String,
        token: RefreshedGoogleToken,
    ) {
        val previousAccessId = prefs.googleDriveTokenCredentialId
        val secret = Secret.of(token.accessToken)
        val stored = try {
            credentialStore.put(
                type = SecretType.OAUTH_ACCESS_TOKEN,
                label = "Google Workspace access token",
                secret = secret,
                expiresAtMillis = token.expiresAtMillis,
            )
        } finally {
            secret.wipe()
        }
        if (stored is VmResult.Success) {
            preferencesRepository.setGoogleDriveTokenCredential(stored.value.id)
            preferencesRepository.setGoogleDriveTokenExpiresAtMillis(token.expiresAtMillis)
            previousAccessId
                ?.takeIf { it != stored.value.id && it != refreshId }
                ?.let { oldId -> runCatching { credentialStore.delete(oldId) } }
        }
        cachedToken = CachedAccessToken(refreshId, token.accessToken, token.expiresAtMillis)
        if (!isAccountEmail(prefs.googleWorkspaceAccountEmail)) {
            runCatching { fetchUserInfoEmail(token.accessToken, persist = true) }
        }
    }

    private suspend fun clearInvalidRefreshCredential(refreshId: String, prefs: UserPreferences) {
        cachedToken = null
        prefs.googleDriveTokenCredentialId
            ?.takeIf { it != refreshId }
            ?.let { accessId -> runCatching { credentialStore.delete(accessId) } }
        if (prefs.googleDriveRefreshTokenCredentialId == refreshId) {
            preferencesRepository.setGoogleDriveRefreshTokenCredential(null)
        }
        if (prefs.googleDriveTokenCredentialId != null) {
            preferencesRepository.setGoogleDriveTokenCredential(null)
        }
        preferencesRepository.setGoogleDriveTokenExpiresAtMillis(0L)
        runCatching { credentialStore.delete(refreshId) }
    }

    private suspend fun readStoredAccessToken(prefs: UserPreferences): String? {
        val id = prefs.googleDriveTokenCredentialId?.takeIf { it.isNotBlank() } ?: return null
        val expiry = prefs.googleDriveTokenExpiresAtMillis
        if (expiry > 0L && expiry <= System.currentTimeMillis() + EXPIRY_SKEW_MILLIS) {
            return null
        }
        return readAccessCredential(id, isDriveAccessToken = true)
    }

    private suspend fun readAccessCredential(
        id: String,
        isDriveAccessToken: Boolean,
    ): String? {
        return when (val res = credentialStore.read(id)) {
            is VmResult.Success -> {
                val token = res.value.useAsString { it.trim() }
                res.value.wipe()
                token.takeIf { it.isNotBlank() }
            }
            is VmResult.Failure -> {
                if (credentialStore.reference(id) is VmResult.Failure) {
                    if (isDriveAccessToken) {
                        val prefs = preferencesRepository.preferences.first()
                        if (prefs.googleDriveTokenCredentialId == id) {
                            preferencesRepository.setGoogleDriveTokenCredential(null)
                            preferencesRepository.setGoogleDriveTokenExpiresAtMillis(0L)
                        }
                    } else {
                        preferencesRepository.setGoogleSheetsTokenCredential(null)
                    }
                }
                null
            }
        }
    }

    private suspend fun executeRefreshRequest(requestBody: FormBody): VmResult<RefreshedGoogleToken> {
        val request = Request.Builder()
            .url(TOKEN_ENDPOINT)
            .post(requestBody)
            .build()
        return when (val res = httpClient.execute(request)) {
            is VmResult.Failure -> VmResult.Failure(mapRefreshFailure(res.error))
            is VmResult.Success -> parseRefreshResponse(res.value)
        }
    }

    private fun parseRefreshResponse(response: String): VmResult<RefreshedGoogleToken> {
        val tokenData = try {
            json.decodeFromString<GoogleTokenResponse>(response)
        } catch (e: Exception) {
            return VmResult.Failure(
                VmError.Network(
                    summary = "Failed to parse Google token refresh response",
                    reason = e.message,
                    cause = e,
                    retryable = false,
                ),
            )
        }
        if (!tokenData.error.isNullOrBlank()) {
            return VmResult.Failure(authErrorFor(tokenData.error, tokenData.error_description))
        }
        val accessToken = tokenData.access_token?.takeIf { it.isNotBlank() }
            ?: return VmResult.Failure(
                VmError.Authentication(
                    summary = "Google token refresh returned no access token",
                    suggestedAction = "Reconnect Google Workspace from Connectors.",
                    realm = REALM,
                ),
            )
        return VmResult.Success(
            RefreshedGoogleToken(
                accessToken = accessToken,
                expiresAtMillis = expiresAtFrom(System.currentTimeMillis(), tokenData.expires_in),
            ),
        )
    }

    private fun mapRefreshFailure(error: VmError): VmError {
        val text = "${error.summary} ${error.reason.orEmpty()}"
        val invalidGrant = text.contains("invalid_grant", ignoreCase = true) ||
            text.contains("expired or revoked", ignoreCase = true) ||
            text.contains("Token has been expired", ignoreCase = true)
        if (!invalidGrant) return error
        return authErrorFor("invalid_grant", "The Google Workspace refresh token was revoked or expired.")
    }

    private fun authErrorFor(code: String, description: String?): VmError.Authentication =
        VmError.Authentication(
            summary = "Google authorization expired ($code)",
            reason = description ?: "The saved Google Workspace grant can no longer refresh access.",
            suggestedAction = "Open Connectors > Google Workspace and reconnect your Google account.",
            realm = REALM,
        )

    internal fun expiresAtFrom(nowMillis: Long, expiresInSeconds: Long?): Long {
        val seconds = expiresInSeconds?.takeIf { it > 0L } ?: DEFAULT_EXPIRES_IN_SECONDS
        return nowMillis + seconds * MILLIS_PER_SECOND
    }

    internal fun isAccountEmail(normalized: String?): Boolean =
        !normalized.isNullOrBlank() && '@' in normalized &&
            normalized.trim().lowercase() != PLACEHOLDER_EMAIL

    companion object {
        const val DEFAULT_CLIENT_ID =
            "1067538652652-3rtonh80siv4an0scham29psk0pilsaq.apps.googleusercontent.com"
        const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        const val USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v3/userinfo"
        const val GMAIL_PROFILE_ENDPOINT = "https://gmail.googleapis.com/gmail/v1/users/me/profile"
        const val PLACEHOLDER_EMAIL = "google-user@vmstudio.digital"
        private const val REALM = "google-workspace"
        private const val DEFAULT_EXPIRES_IN_SECONDS = 3_600L
        private const val EXPIRY_SKEW_MILLIS = 5L * 60L * 1_000L
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
