package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.drive.GoogleDriveManager
import digital.vmstudio.code.core.connectors.google.GoogleAuthClient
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
 * encrypted credentials via [SecureCredentialStore].
 */
@Singleton
class GoogleDriveConnector @Inject constructor(
    private val driveManager: GoogleDriveManager,
    private val googleAuthClient: GoogleAuthClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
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
        val next = if (hasRefresh || hasAccess) {
            ConnectorStatus.CONNECTED
        } else {
            ConnectorStatus.NOT_CONFIGURED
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
        val prefs = preferencesRepository.preferences.first()
        val accessToken: String? = resolveActiveAccessToken(
            refreshCredId = prefs.googleDriveRefreshTokenCredentialId,
            accessCredId = prefs.googleDriveTokenCredentialId,
        )
        if (accessToken.isNullOrBlank()) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(false, null, "Drive access unavailable. Check your connection or review Google Workspace permissions.")
        }
        return when (val listRes = driveManager.listBackups(accessToken)) {
            is VmResult.Success -> {
                cachedStatus = ConnectorStatus.CONNECTED
                ConnectorResult(true, "Google Workspace connected (${listRes.value.size} Drive backups)")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, listRes.error.displayText())
            }
        }
    }

    private suspend fun resolveActiveAccessToken(refreshCredId: String?, accessCredId: String?): String? {
        if (!refreshCredId.isNullOrBlank()) {
            when (val res = credentialStore.read(refreshCredId)) {
                is VmResult.Success -> {
                    val refreshed = try {
                        googleAuthClient.refreshDriveAccessToken(res.value)
                    } finally {
                        res.value.wipe()
                    }
                    if (refreshed is VmResult.Success && refreshed.value.isNotBlank()) {
                        return refreshed.value
                    }
                }
                is VmResult.Failure -> {
                    if (credentialStore.reference(refreshCredId) is VmResult.Failure) {
                        preferencesRepository.setGoogleDriveRefreshTokenCredential(null)
                    }
                }
            }
        }
        if (!accessCredId.isNullOrBlank()) {
            when (val res = credentialStore.read(accessCredId)) {
                is VmResult.Success -> {
                    return try {
                        res.value.useAsString { it.trim().takeIf { s -> s.isNotBlank() } }
                    } finally {
                        res.value.wipe()
                    }
                }
                is VmResult.Failure -> {
                    if (credentialStore.reference(accessCredId) is VmResult.Failure) {
                        preferencesRepository.setGoogleDriveTokenCredential(null)
                    }
                }
            }
        }
        return null
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val token = settings["token"]?.trim()?.takeIf { it.isNotBlank() }
            ?: return ConnectorResult(false, null, "Review Google Workspace permissions above or provide an OAuth token.")
        val previousId = preferencesRepository.preferences.first().googleDriveTokenCredentialId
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
                preferencesRepository.setGoogleDriveTokenCredential(stored.value.id)
                previousId?.takeIf { it != stored.value.id }?.let { oldId ->
                    runCatching { credentialStore.delete(oldId) }
                }
                cachedStatus = ConnectorStatus.CONNECTED
                ConnectorResult(true, "Google Workspace configured")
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
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "Google Workspace disconnected")
    }
}
