package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.drive.GoogleDriveManager
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for Google Drive storage.
 *
 * Delegates to GoogleDriveManager for backup operations and uses the
 * SecureCredentialStore for OAuth token credentials.
 */
@Singleton
class GoogleDriveConnector @Inject constructor(
    private val driveManager: GoogleDriveManager,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) : Connector {

    override val info = ConnectorInfo(
        id = "google-drive",
        name = "Google Drive",
        category = ConnectorCategory.STORAGE,
        description = "Back up projects, sync files, and store archives in Google Drive.",
        capabilities = setOf(ConnectorCapability.BACKUP, ConnectorCapability.SYNC, ConnectorCapability.LIST_FILES),
        requiresConfiguration = true,
    )

    override val status: ConnectorStatus
        get() = when {
            preferencesRepository.preferences.first().googleDriveTokenCredentialId != null ->
                ConnectorStatus.CONNECTED
            else -> ConnectorStatus.NOT_CONFIGURED
        }

    override suspend fun status(): ConnectorStatus = this.status

    override suspend fun testConnection(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        val credId = prefs.googleDriveTokenCredentialId
        if (credId.isNullOrBlank()) {
            return ConnectorResult(false, null, "No Google Drive token configured")
        }
        return when (val res = credentialStore.read(credId)) {
            is VmResult.Success -> {
                val token = res.value.useAsString { it.trim().takeIf { it.isNotBlank() } }
                res.value.wipe()
                if (token.isNullOrBlank()) {
                    ConnectorResult(false, null, "Stored Google Drive token is empty")
                } else {
                    // Lightweight check: list root folder
                    when (val listRes = driveManager.listBackups(token)) {
                        is VmResult.Success -> ConnectorResult(true, "Google Drive connected (${listRes.value.size} backup files)")
                        is VmResult.Failure -> ConnectorResult(false, null, listRes.error.summary ?: "Connection test failed")
                    }
                }
            }
            is VmResult.Failure -> ConnectorResult(false, null, res.error.summary ?: "Could not read stored token")
        }
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val token = settings["token"]?.trim()?.takeIf { it.isNotBlank() }
        if (token == null) {
            return ConnectorResult(false, null, "OAuth access token is required")
        }
        // Store token in secure credential store
        val secret = digital.vmstudio.code.core.security.model.Secret.of(token)
        return when (val stored = credentialStore.put(
            type = digital.vmstudio.code.core.security.model.SecretType.GENERIC,
            label = "Google Drive OAuth Token",
            secret = secret,
        )) {
            is VmResult.Success -> {
                preferencesRepository.setGoogleDriveTokenCredential(stored.value.id)
                ConnectorResult(true, "Google Drive configured")
            }
            is VmResult.Failure -> ConnectorResult(false, null, stored.error.summary ?: "Could not save token")
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val prefs = preferencesRepository.preferences.first()
        prefs.googleDriveTokenCredentialId?.let { credentialStore.delete(it) }
        preferencesRepository.setGoogleDriveTokenCredential(null)
        return ConnectorResult(true, "Google Drive disconnected")
    }
}
