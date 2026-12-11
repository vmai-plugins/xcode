package digital.vmstudio.code.core.connectors.google

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Resolves a usable Google access token for Drive and Sheets from securely stored OAuth credentials. */
@Singleton
class GoogleWorkspaceTokenProvider @Inject constructor(
    private val authClient: GoogleAuthClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) {
    private val refreshMutex = Mutex()
    @Volatile private var cachedToken: String? = null
    @Volatile private var cachedAtMillis: Long = 0L
    @Volatile private var cachedCredentialIds: String? = null

    suspend fun accessToken(): VmResult<String> = refreshMutex.withLock { resolveAccessToken() }

    private suspend fun resolveAccessToken(): VmResult<String> {
        val now = System.currentTimeMillis()
        val prefs = preferencesRepository.preferences.first()
        val refreshId = prefs.googleDriveRefreshTokenCredentialId
        val credentialIds = "$refreshId:${prefs.googleDriveTokenCredentialId}"
        cachedToken?.takeIf {
            cachedCredentialIds == credentialIds && now - cachedAtMillis < TOKEN_CACHE_TTL_MILLIS
        }?.let { return VmResult.Success(it) }
        if (!refreshId.isNullOrBlank()) {
            val refreshSecret = when (val stored = credentialStore.read(refreshId)) {
                is VmResult.Success -> stored.value
                is VmResult.Failure -> return VmResult.Failure(
                    VmError.Authentication(
                        summary = "Google refresh credential is unavailable",
                        reason = stored.error.summary,
                        suggestedAction = "Disconnect Google Workspace and sign in again.",
                    ),
                )
            }

            val refreshed = try {
                authClient.refreshDriveAccessToken(refreshSecret)
            } finally {
                refreshSecret.wipe()
            }
            val token = when (refreshed) {
                is VmResult.Success -> refreshed.value.trim().takeIf { it.isNotEmpty() }
                is VmResult.Failure -> return refreshed
            } ?: return VmResult.Failure(VmError.Authentication(summary = "Google returned an empty access token"))

            val accessSecret = Secret.of(token)
            val saved = try {
                credentialStore.put(SecretType.OAUTH_ACCESS_TOKEN, "Google Workspace access token", accessSecret)
            } finally {
                accessSecret.wipe()
            }
            when (saved) {
                is VmResult.Success -> {
                    val previousAccessId = prefs.googleDriveTokenCredentialId
                    preferencesRepository.setGoogleDriveTokenCredential(saved.value.id)
                    previousAccessId?.takeIf { it != saved.value.id }?.let { credentialStore.delete(it) }
                }
                is VmResult.Failure -> return VmResult.Failure(
                    VmError.Unexpected(
                        summary = "Google token refreshed but could not be stored securely",
                        reason = saved.error.summary,
                    ),
                )
            }
            cachedToken = token
            cachedAtMillis = now
            cachedCredentialIds = "$refreshId:${preferencesRepository.preferences.first().googleDriveTokenCredentialId}"
            return VmResult.Success(token)
        }

        val accessId = prefs.googleDriveTokenCredentialId
            ?: return VmResult.Failure(VmError.Authentication(summary = "Google Workspace is not connected"))
        val reference = credentialStore.reference(accessId)
        if (reference is VmResult.Success && reference.value.label == "Hub Google Drive Token") {
            return VmResult.Failure(VmError.Authentication(summary = "Connect your Google account to open personal Drive."))
        }
        return when (val stored = credentialStore.read(accessId)) {
            is VmResult.Success -> {
                val token = try {
                    stored.value.useAsString { it.trim().takeIf(String::isNotEmpty) }
                } finally {
                    stored.value.wipe()
                } ?: return VmResult.Failure(VmError.Authentication(summary = "Google access token is empty"))
                cachedToken = token
                cachedAtMillis = now
                cachedCredentialIds = credentialIds
                VmResult.Success(token)
            }
            is VmResult.Failure -> VmResult.Failure(
                VmError.Authentication(
                    summary = "Google access credential is unavailable",
                    reason = stored.error.summary,
                    suggestedAction = "Disconnect Google Workspace and sign in again.",
                ),
            )
        }
    }

    suspend fun clearCache() = refreshMutex.withLock {
        cachedToken = null
        cachedAtMillis = 0L
        cachedCredentialIds = null
    }

    private companion object {
        const val TOKEN_CACHE_TTL_MILLIS = 45 * 60 * 1000L
    }
}
