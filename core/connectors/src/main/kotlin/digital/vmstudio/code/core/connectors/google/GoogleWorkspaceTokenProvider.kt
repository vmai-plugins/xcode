package digital.vmstudio.code.core.connectors.google

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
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
    @Volatile private var expiresAtMillis: Long = 0L
    @Volatile private var cachedCredentialIds: String? = null

    suspend fun accessToken(): VmResult<String> = refreshMutex.withLock { resolveAccessToken() }

    private suspend fun resolveAccessToken(): VmResult<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        val prefs = preferencesRepository.preferences.first()
        val refreshId = prefs.googleDriveRefreshTokenCredentialId
        val credentialIds = "$refreshId:${prefs.googleDriveTokenCredentialId}"
        cachedToken?.takeIf {
            cachedCredentialIds == credentialIds && now < expiresAtMillis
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
            val response = when (refreshed) {
                is VmResult.Success -> refreshed.value
                is VmResult.Failure -> return refreshed
            }
            val token = response.value.trim().takeIf(String::isNotEmpty)
                ?: return VmResult.Failure(VmError.Authentication(summary = "Google returned an empty access token"))

            cachedToken = token
            expiresAtMillis = now + (response.expiresInSeconds ?: 0).coerceAtLeast(0) * 1_000L
            cachedCredentialIds = credentialIds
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

    suspend fun <T> withDriveAccess(request: suspend (String) -> VmResult<T>): VmResult<T> {
        val token = when (val access = accessToken()) {
            is VmResult.Failure -> return access
            is VmResult.Success -> access.value
        }
        val result = request(token)
        if (!result.isExpiredAccess()) return result

        val renewed = refreshMutex.withLock {
            if (cachedToken == token) expiresAtMillis = 0L
            val prefs = preferencesRepository.preferences.first()
            if (prefs.googleDriveRefreshTokenCredentialId == null) return@withLock reconnectRequired()
            resolveAccessToken()
        }
        val retry = when (renewed) {
            is VmResult.Failure -> renewed
            is VmResult.Success -> request(renewed.value)
        }
        if (retry.isExpiredAccess()) {
            refreshMutex.withLock {
                if (renewed is VmResult.Success && cachedToken == renewed.value) expiresAtMillis = 0L
            }
            return reconnectRequired()
        }
        return if (renewed is VmResult.Failure && renewed.error is VmError.Authentication) {
            reconnectRequired()
        } else retry
    }

    private fun VmResult<*>.isExpiredAccess(): Boolean {
        val error = (this as? VmResult.Failure)?.error ?: return false
        return (error is VmError.Authentication && error.summary.contains("401")) ||
            (error is VmError.Network && error.statusCode == 401)
    }

    private fun reconnectRequired() =
        VmResult.Failure(VmError.Authentication(summary = "Reconnect Google Workspace to restore Drive access"))

    suspend fun clearCache() = refreshMutex.withLock {
        cachedToken = null
        expiresAtMillis = 0L
        cachedCredentialIds = null
    }
}
