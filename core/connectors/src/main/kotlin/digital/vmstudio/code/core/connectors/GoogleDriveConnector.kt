package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.drive.GoogleDriveClient
import digital.vmstudio.code.core.connectors.google.GoogleAuthClient
import digital.vmstudio.code.core.connectors.google.GoogleDriveAuthorization
import digital.vmstudio.code.core.connectors.google.GoogleDriveOAuthState
import digital.vmstudio.code.core.connectors.google.GoogleWorkspaceTokenProvider
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** Connects the personal Google account used by Drive and Sheets. */
@Singleton
class GoogleDriveConnector @Inject constructor(
    private val driveClient: GoogleDriveClient,
    private val googleAuthClient: GoogleAuthClient,
    private val oauth: GoogleDriveOAuthState,
    private val tokenProvider: GoogleWorkspaceTokenProvider,
    private val preferences: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) : Connector {
    @Volatile private var cachedStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "google-drive",
        name = "Google Workspace",
        category = ConnectorCategory.STORAGE,
        description = "Browse Drive and work with Google Sheets from X-Codes.",
        capabilities = setOf(
            ConnectorCapability.BACKUP,
            ConnectorCapability.SYNC,
            ConnectorCapability.LIST_FILES,
            ConnectorCapability.TEST_CONNECTION,
        ),
        requiresConfiguration = true,
        primaryOAuthLabel = "Continue with Google",
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val prefs = preferences.preferences.first()
        val refresh = prefs.googleDriveRefreshTokenCredentialId?.let { credentialStore.reference(it) }
        val access = prefs.googleDriveTokenCredentialId?.let { credentialStore.reference(it) }
        val hasPersonalAccess = access is VmResult.Success && access.value.label != "Hub Google Drive Token"
        return (if (refresh is VmResult.Success || hasPersonalAccess) ConnectorStatus.CONNECTED
            else ConnectorStatus.NOT_CONFIGURED).also { cachedStatus = it }
    }

    override suspend fun currentFieldValues(): Map<String, String> =
        preferences.preferences.first().googleWorkspaceEmail?.let { mapOf("email" to it) }.orEmpty()

    override suspend fun startOneClickOAuth(openUrl: (String) -> Unit): ConnectorResult {
        val url = googleAuthClient.buildWorkspaceAuthorizationUri().toString()
        oauth.update(GoogleDriveAuthorization.InBrowser(url))
        openUrl(url)
        return ConnectorResult(true)
    }

    fun cancelAuthorization(error: String? = null) {
        googleAuthClient.cancelDriveAuthorization()
        oauth.update(error?.let { GoogleDriveAuthorization.Failed(it) } ?: GoogleDriveAuthorization.Idle)
    }

    override suspend fun testConnection(): ConnectorResult {
        return when (val token = tokenProvider.accessToken()) {
            is VmResult.Failure -> ConnectorResult(false, error = token.error.displayText())
            is VmResult.Success -> when (val res = driveClient.listFolderPage(token.value, folderId = null)) {
                is VmResult.Failure -> ConnectorResult(false, error = res.error.displayText())
                is VmResult.Success -> ConnectorResult(true, "Drive access verified")
            }
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult =
        ConnectorResult(false, error = "Choose Continue with Google to connect your account.")

    override suspend fun disconnect(): ConnectorResult {
        cancelAuthorization()
        val snapshot = preferences.preferences.first()
        preferences.setGoogleWorkspaceConnection(accessId = null, refreshId = null, email = null)
        tokenProvider.clearCache()
        listOfNotNull(snapshot.googleDriveTokenCredentialId, snapshot.googleDriveRefreshTokenCredentialId)
            .distinct().forEach { credentialStore.delete(it) }
        cachedStatus = ConnectorStatus.NOT_CONFIGURED
        return ConnectorResult(true, "Google disconnected")
    }
}
