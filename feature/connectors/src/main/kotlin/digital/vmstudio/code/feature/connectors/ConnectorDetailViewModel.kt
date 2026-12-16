package digital.vmstudio.code.feature.connectors

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.mcp.McpManager
import digital.vmstudio.code.core.ai.mcp.McpServerConfig
import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.ConnectorFieldSpec
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import digital.vmstudio.code.core.connectors.GoogleDriveConnector
import digital.vmstudio.code.core.connectors.google.GoogleDriveAuthorization
import digital.vmstudio.code.core.connectors.google.GoogleDriveOAuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Ui state for an individual connector detail screen. */
data class ConnectorDetailUiState(
    val connectorId: String? = null,
    val connectorName: String = "",
    val description: String = "",
    val category: String = "",
    val status: ConnectorStatus = ConnectorStatus.DISCONNECTED,
    val capabilities: List<String> = emptyList(),
    val configFields: List<ConnectorFieldSpec> = emptyList(),
    val fieldValues: Map<String, String> = emptyMap(),
    val primaryOAuthLabel: String? = null,
    val isConfiguring: Boolean = false,
    val isTesting: Boolean = false,
    val testResult: ConnectorResult? = null,
    val configResult: ConnectorResult? = null,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val githubPendingCode: String? = null,
    val githubVerificationUrl: String? = null,
    val accountConfigured: Boolean = false,
    val authorizationMessage: String? = null,
    val authorizationError: String? = null,
    val error: String? = null,
)

@HiltViewModel
class ConnectorDetailViewModel @Inject constructor(
    private val registry: ConnectorRegistry,
    private val gitHubAuthCoordinator: GitHubAuthCoordinator,
    private val mcpManager: McpManager,
    private val preferencesRepository: UserPreferencesRepository,
    private val googleOAuth: GoogleDriveOAuthState,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConnectorDetailUiState())
    val uiState: StateFlow<ConnectorDetailUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null

    private var observationJob: Job? = null

    fun load(connectorId: String) {
        val connector = registry.find(connectorId)
        if (connector == null) {
            _uiState.update { it.copy(connectorId = connectorId, error = "Connector '$connectorId' not found.") }
            return
        }
        val info = connector.info
        val initialDefaults = info.configFields.associate { it.key to it.defaultValue }
        _uiState.update {
            it.copy(
                connectorId = info.id,
                connectorName = info.name,
                description = info.description,
                category = info.category.name.replace('_', ' '),
                status = connector.status,
                capabilities = info.capabilities.map { cap -> cap.name.replace('_', ' ') },
                configFields = info.configFields,
                fieldValues = if (it.connectorId == info.id && it.fieldValues.isNotEmpty()) it.fieldValues else initialDefaults,
                primaryOAuthLabel = info.primaryOAuthLabel,
                error = null,
            )
        }
        viewModelScope.launch {
            val status = connector.status()
            val storedFields = connector.currentFieldValues()
            _uiState.update { current ->
                current.copy(
                    status = if (current.status == ConnectorStatus.CONNECTING) current.status else status,
                    accountConfigured = status == ConnectorStatus.CONNECTED,
                    fieldValues = initialDefaults + current.fieldValues + storedFields,
                )
            }
        }
        observationJob?.cancel()
        observationJob = viewModelScope.launch {
            when (connectorId) {
                "github" -> {
                    gitHubAuthCoordinator.state.collect { gh ->
                        val configured = connector.status() == ConnectorStatus.CONNECTED
                        _uiState.update { cur ->
                            cur.copy(
                                status = when {
                                    gh.isAuthenticating -> ConnectorStatus.CONNECTING
                                    configured -> ConnectorStatus.CONNECTED
                                    gh.error != null -> ConnectorStatus.ERROR
                                    else -> ConnectorStatus.NOT_CONFIGURED
                                },
                                githubPendingCode = gh.pendingDeviceAuth?.userCode,
                                githubVerificationUrl = gh.authorizationUrl ?: gh.pendingDeviceAuth?.verificationUrlWithCode,
                                accountConfigured = configured,
                                authorizationMessage = gh.statusMessage.takeIf { gh.isAuthenticating },
                                authorizationError = gh.error?.displayText(),
                                fieldValues = if (configured) gh.username?.let { mapOf("username" to it) } ?: cur.fieldValues
                                else emptyMap(),
                            )
                        }
                    }
                }
                "mcp" -> {
                    mcpManager.servers.collect { servers ->
                        _uiState.update { cur ->
                            cur.copy(
                                mcpServers = servers,
                                status = when {
                                    servers.any { it.isEnabled } -> ConnectorStatus.CONNECTED
                                    servers.isNotEmpty() -> ConnectorStatus.DISCONNECTED
                                    else -> ConnectorStatus.NOT_CONFIGURED
                                },
                            )
                        }
                    }
                }
                "google-drive" -> {
                    combine(preferencesRepository.preferences, googleOAuth.state) { _, auth -> auth }.collect { auth ->
                        val configured = connector.status() == ConnectorStatus.CONNECTED
                        val account = if (configured) connector.currentFieldValues() else emptyMap()
                        _uiState.update { cur ->
                            cur.copy(
                                status = when (auth) {
                                    is GoogleDriveAuthorization.InBrowser, GoogleDriveAuthorization.Completing ->
                                        ConnectorStatus.CONNECTING
                                    else -> if (configured) ConnectorStatus.CONNECTED else ConnectorStatus.NOT_CONFIGURED
                                },
                                accountConfigured = configured,
                                fieldValues = account,
                                githubVerificationUrl = (auth as? GoogleDriveAuthorization.InBrowser)?.url,
                                authorizationMessage = when (auth) {
                                    is GoogleDriveAuthorization.InBrowser -> "Finish authorization in your browser."
                                    GoogleDriveAuthorization.Completing -> "Completing Google sign-in…"
                                    else -> null
                                },
                                authorizationError = (auth as? GoogleDriveAuthorization.Failed)?.message,
                            )
                        }
                    }
                }
                "omniroute" -> {
                    preferencesRepository.preferences.collect {
                        val liveStatus = connector.status()
                        val storedFields = connector.currentFieldValues()
                        _uiState.update { cur ->
                            cur.copy(
                                status = if (cur.status == ConnectorStatus.CONNECTING && liveStatus != ConnectorStatus.CONNECTED) {
                                    ConnectorStatus.CONNECTING
                                } else {
                                    liveStatus
                                },
                                fieldValues = initialDefaults + cur.fieldValues + storedFields,
                            )
                        }
                    }
                }
            }
        }
    }

    fun connectGoogle(data: android.content.Intent? = null, resolve: (android.app.PendingIntent) -> Unit) {
        val connector = registry.find("google-drive") as? GoogleDriveConnector ?: return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(testResult = null, configResult = null, error = null, authorizationError = null) }
            connector.connectDevice(data, resolve)
        }
    }

    fun startOneClickOAuth(openUrl: (String) -> Unit) {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(isConfiguring = true, configResult = null, testResult = null, error = null, authorizationError = null) }
            try {
                val result = connector.startOneClickOAuth(openUrl)
                if (connector.info.id == "github" || connector.info.id == "google-drive") {
                    _uiState.update { it.copy(isConfiguring = false) }
                    return@launch
                }
                val status = if (connector.status == ConnectorStatus.CONNECTING) {
                    ConnectorStatus.CONNECTING
                } else {
                    connector.status()
                }
                val refreshedFields = connector.currentFieldValues()
                _uiState.update { current ->
                    current.copy(
                        isConfiguring = false,
                        configResult = result,
                        status = status,
                        fieldValues = current.fieldValues + refreshedFields,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(isConfiguring = false, error = e.message) }
            }
        }
    }

    fun cancelAuthorization(browserError: String? = null) {
        when (val connector = registry.find(uiState.value.connectorId.orEmpty())) {
            is GoogleDriveConnector -> connector.cancelAuthorization(browserError)
            else -> if (uiState.value.connectorId == "github") gitHubAuthCoordinator.cancelSignIn()
        }
        if (browserError != null) _uiState.update { it.copy(error = browserError) }
    }

    fun testConnection() {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
        if (connector.info.id in setOf("github", "google-drive") &&
            (!uiState.value.accountConfigured || uiState.value.status == ConnectorStatus.CONNECTING)
        ) return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(isTesting = true, testResult = null, error = null) }
            try {
                val result = connector.testConnection()
                val refreshedStatus = connector.status()
                _uiState.update {
                    it.copy(
                        isTesting = false,
                        testResult = result,
                        accountConfigured = refreshedStatus == ConnectorStatus.CONNECTED,
                        status = if (result.success) ConnectorStatus.CONNECTED else refreshedStatus.takeUnless { s -> s == ConnectorStatus.CONNECTED } ?: ConnectorStatus.ERROR,
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isTesting = false, error = e.message) }
            }
        }
    }

    fun configure(settings: Map<String, String>) {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(isConfiguring = true, configResult = null, testResult = null, error = null, authorizationError = null) }
            try {
                val result = connector.configure(settings)
                val liveStatus = connector.status()
                _uiState.update {
                    it.copy(
                        isConfiguring = false,
                        configResult = result,
                        status = if (result.success) liveStatus else ConnectorStatus.ERROR,
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isConfiguring = false, error = e.message) }
            }
        }
    }

    fun toggleMcpServer(id: String, enabled: Boolean) {
        viewModelScope.launch {
            mcpManager.toggleServer(id, enabled)
        }
    }

    fun testMcpServer(server: McpServerConfig) {
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(isTesting = true, testResult = null) }
            try {
                val res = mcpManager.testServer(server)
                _uiState.update {
                    it.copy(
                        isTesting = false,
                        testResult = when (res) {
                            is VmResult.Success -> ConnectorResult(true, "${server.name}: ${res.value.size} tool(s) discovered")
                            is VmResult.Failure -> ConnectorResult(false, null, "${server.name}: ${res.error.displayText()}")
                        },
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isTesting = false, error = e.message) }
            }
        }
    }

    fun deleteMcpServer(id: String) {
        viewModelScope.launch {
            mcpManager.removeServer(id)
        }
    }

    fun disconnect() {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
        if (uiState.value.isConfiguring) return
        _uiState.update { it.copy(isConfiguring = true, error = null) }
        viewModelScope.launch {
            try {
                val result = connector.disconnect()
                val refreshed = connector.status()
                _uiState.update {
                    it.copy(
                        status = refreshed,
                        accountConfigured = refreshed == ConnectorStatus.CONNECTED,
                        configResult = result,
                        testResult = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(error = "Could not disconnect. Try again.") }
            } finally {
                _uiState.update { it.copy(isConfiguring = false) }
            }
        }
    }
}
