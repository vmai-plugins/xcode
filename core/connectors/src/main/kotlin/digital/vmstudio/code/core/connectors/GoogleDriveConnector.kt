package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.drive.GoogleDriveManager
import digital.vmstudio.code.core.connectors.google.GoogleAuthClient
import digital.vmstudio.code.core.security.google.GoogleWorkspaceTokenManager
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for Google Workspace (Drive, Sheets & Gmail).
 *
 * Uses unified 1-click Google OAuth via [GoogleAuthClient] and stores
 * encrypted credentials via [SecureCredentialStore]. Every token consumer
 * resolves through [GoogleWorkspaceTokenManager] so expired access tokens are
 * refreshed instead of surfacing as intermittent Drive/Gmail failures.
 */
@Singleton
class GoogleDriveConnector @Inject constructor(
    private val driveManager: GoogleDriveManager,
    private val googleAuthClient: GoogleAuthClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
    private val tokenManager: GoogleWorkspaceTokenManager,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "google-drive",
        name = "Google Workspace (Drive, Sheets & Gmail)",
        category = ConnectorCategory.STORAGE,
        description = "Signing in to X-Codes does not grant file access. This optional connection requests full Drive access, Sheets access and permission to read and modify Gmail.",
        capabilities = setOf(ConnectorCapability.BACKUP, ConnectorCapability.SYNC, ConnectorCapability.LIST_FILES),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec(
                key = "token",
                label = "Custom OAuth Access Token (optional override)",
                placeholder = "ya29...",
                isSecret = true,
                required = false,
            ),
        ),
        primaryOAuthLabel = "Review Google Workspace permissions",
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val prefs = preferencesRepository.preferences.first()
        val hasRefresh = prefs.googleDriveRefreshTokenCredentialId?.let {
            credentialStore.reference(it) is VmResult.Success
        } ?: false
        val hasAccess = prefs.googleDriveTokenCredentialId?.let {
            credentialStore.reference(it) is VmResult.Success
        } ?: false
        val expiry = prefs.googleDriveTokenExpiresAtMillis
        val storedAccessUsable = hasAccess &&
            (expiry == 0L || expiry > System.currentTimeMillis() + EXPIRY_GRACE_MILLIS)
        val next = when {
            hasRefresh || storedAccessUsable -> ConnectorStatus.CONNECTED
            hasAccess -> ConnectorStatus.ERROR
            else -> ConnectorStatus.NOT_CONFIGURED
        }
        cachedStatus = next
        return next
    }

    override suspend fun startOneClickOAuth(openUrl: (String) -> Unit): ConnectorResult {
        cachedStatus = ConnectorStatus.CONNECTING
        val url = googleAuthClient.buildWorkspaceAuthorizationUri().toString()
        openUrl(url)
        return ConnectorResult(
            success = true,
            message = "Complete 1-click Google sign-in in your browser…",
        )
    }

    override suspend fun testConnection(): ConnectorResult {
        val accessToken = when (val resolved = tokenManager.resolveDriveAccessToken()) {
            is VmResult.Success -> resolved.value
            is VmResult.Failure -> {
                val prefs = preferencesRepository.preferences.first()
                val configured = !prefs.googleDriveRefreshTokenCredentialId.isNullOrBlank() ||
                    !prefs.googleDriveTokenCredentialId.isNullOrBlank()
                cachedStatus = if (configured) ConnectorStatus.ERROR else ConnectorStatus.NOT_CONFIGURED
                val hint = if (resolved.error is VmError.Authentication) {
                    " ${resolved.error.suggestedAction.orEmpty()}"
                } else {
                    ""
                }
                return ConnectorResult(
                    false,
                    null,
                    "Google Workspace is not available: ${resolved.error.displayText()}$hint",
                )
            }
        }
        if (accessToken.isNullOrBlank()) {
            val prefs = preferencesRepository.preferences.first()
            val configured = !prefs.googleDriveRefreshTokenCredentialId.isNullOrBlank() ||
                !prefs.googleDriveTokenCredentialId.isNullOrBlank()
            cachedStatus = if (configured) ConnectorStatus.ERROR else ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(
                false,
                null,
                "Drive access unavailable. Reconnect Google Workspace in Connectors.",
            )
        }
        val driveResult = driveManager.listBackups(accessToken)
        if (driveResult is VmResult.Failure) {
            cachedStatus = ConnectorStatus.ERROR
            return ConnectorResult(false, null, driveResult.error.displayText())
        }
        val backups = (driveResult as VmResult.Success).value
        val gmailEmail = when (val gmailResult = tokenManager.fetchGmailProfileEmail(accessToken)) {
            is VmResult.Success -> gmailResult.value
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                return ConnectorResult(
                    false,
                    null,
                    "Drive access verified, but Gmail access failed: ${gmailResult.error.displayText()}. " +
                        "Reconnect Google Workspace and grant Gmail permission.",
                )
            }
        }
        cachedStatus = ConnectorStatus.CONNECTED
        return ConnectorResult(
            true,
            "Google Workspace verified for $gmailEmail (Drive: ${backups.size} backups · Gmail: ready)",
        )
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val token = settings["token"]?.trim()?.takeIf { it.isNotBlank() }
            ?: return ConnectorResult(false, null, "Review Google Workspace permissions above or provide an OAuth token.")
        val previous = preferencesRepository.preferences.first()
        val secret = Secret.of(token)
        val stored = try {
            credentialStore.put(
                type = SecretType.OAUTH_ACCESS_TOKEN,
                label = "Google Workspace OAuth Token",
                secret = secret,
            )
        } finally {
            secret.wipe()
        }
        return when (stored) {
            is VmResult.Success -> {
                // A manually supplied access token intentionally overrides any older
                // refresh grant so the new token is what every consumer resolves.
                previous.googleDriveRefreshTokenCredentialId?.let { oldId ->
                    runCatching { credentialStore.delete(oldId) }
                }
                preferencesRepository.setGoogleDriveRefreshTokenCredential(null)
                preferencesRepository.setGoogleDriveTokenCredential(stored.value.id)
                preferencesRepository.setGoogleDriveTokenExpiresAtMillis(0L)
                previous.googleDriveTokenCredentialId
                    ?.takeIf { it != stored.value.id }
                    ?.let { oldId -> runCatching { credentialStore.delete(oldId) } }
                val emailResult = tokenManager.fetchUserInfoEmail(token)
                val suffix = (emailResult as? VmResult.Success)?.value?.let { " for $it" }.orEmpty()
                cachedStatus = ConnectorStatus.CONNECTED
                ConnectorResult(true, "Google Workspace configured$suffix")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, stored.error.displayText())
            }
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.googleDriveTokenCredentialId?.let { runCatching { credentialStore.delete(it) } }
        prefs.googleDriveRefreshTokenCredentialId?.let { runCatching { credentialStore.delete(it) } }
        preferencesRepository.setGoogleDriveTokenCredential(null)
        preferencesRepository.setGoogleDriveRefreshTokenCredential(null)
        preferencesRepository.setGoogleDriveTokenExpiresAtMillis(0L)
        preferencesRepository.setGoogleWorkspaceAccountEmail(null)
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "Google Workspace disconnected")
    }

    private companion object {
        const val EXPIRY_GRACE_MILLIS = 60_000L
    }
}
