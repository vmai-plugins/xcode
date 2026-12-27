package digital.vmstudio.code.feature.connectors

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.mcp.McpManager
import digital.vmstudio.code.core.ai.sync.ChatHistorySyncService
import digital.vmstudio.code.core.ai.mcp.McpServerConfig
import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.ConnectorAction
import digital.vmstudio.code.core.connectors.ConnectorFieldSpec
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import digital.vmstudio.code.core.connectors.HubConnector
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
    val isPerformingAction: Boolean = false,
    val isSyncingHub: Boolean = false,
    val availableActions: List<ConnectorAction> = emptyList(),
    val testResult: ConnectorResult? = null,
    val configResult: ConnectorResult? = null,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val githubPendingCode: String? = null,
    val githubVerificationUrl: String? = null,
    val error: String? = null,
    val googleAccountEmail: String? = null,
    val chatSyncState: String? = null,
    val chatSyncDetail: String? = null,
    val isSyncingChatNow: Boolean = false,
)

@HiltViewModel
class ConnectorDetailViewModel @Inject constructor(
    private val registry: ConnectorRegistry,
    private val gitHubAuthCoordinator: GitHubAuthCoordinator,
    private val mcpManager: McpManager,
    private val preferencesRepository: UserPreferencesRepository,
    private val chatHistorySyncService: ChatHistorySyncService,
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
                availableActions = connector.supportedActions(),
                error = null,
            )
        }
        viewModelScope.launch {
            val status = connector.status()
            val storedFields = connector.currentFieldValues()
            _uiState.update { current ->
                current.copy(
                    status = status,
                    fieldValues = initialDefaults + current.fieldValues + storedFields,
                )
            }
        }
        observationJob?.cancel()
        observationJob = viewModelScope.launch {
            when (connectorId) {
                "github" -> {
                    gitHubAuthCoordinator.state.collect { gh ->
                        _uiState.update { cur ->
                            cur.copy(
                                status = when {
                                    gh.isAuthenticating -> ConnectorStatus.CONNECTING
                                    gh.isConnected -> ConnectorStatus.CONNECTED
                                    gh.error != null -> ConnectorStatus.ERROR
                                    else -> ConnectorStatus.NOT_CONFIGURED
                                },
                                githubPendingCode = gh.pendingDeviceAuth?.userCode,
                                githubVerificationUrl = gh.pendingDeviceAuth?.verificationUrlWithCode,
                                configResult = gh.statusMessage?.let { msg ->
                                    ConnectorResult(
                                        success = gh.error == null,
                                        message = if (gh.error == null) msg else null,
                                        error = gh.error?.displayText() ?: if (gh.isConnected) null else msg,
                                    )
                                } ?: cur.configResult,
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
                "vm-hub", "google-drive", "omniroute" -> {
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
                    chatHistorySyncService.status.collect { sync ->
                        _uiState.update { cur ->
                            cur.copy(
                                googleAccountEmail = sync.accountEmail ?: cur.googleAccountEmail,
                                chatSyncState = sync.state.name,
                                chatSyncDetail = sync.detail.ifBlank { cur.chatSyncDetail },
                            )
                        }
                    }
                }
            }
        }
    }

    fun startOneClickOAuth(openUrl: (String) -> Unit) {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(isConfiguring = true, configResult = null, error = null) }
            try {
                val result = connector.startOneClickOAuth(openUrl)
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
            } catch (e: Exception) {
                _uiState.update { it.copy(isConfiguring = false, error = e.message) }
            }
        }
    }

    fun cancelGitHubAuth() {
        gitHubAuthCoordinator.cancelSignIn()
    }

    /**
     * Runs one of the connector's own actions, e.g. sending a real test message.
     *
     * Kept separate from [testConnection] because the two are not interchangeable:
     * a connection check is a probe, while sending a message has a side effect outside
     * the app. Sharing one flag and one result slot would let a probe's spinner and
     * a real send's outcome overwrite each other's state on screen.
     */
    fun syncChatHistoryNow() {
        val id = uiState.value.connectorId.orEmpty()
        if (id != "google-drive" && id != "vm-hub") return
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncingChatNow = true) }
            chatHistorySyncService.syncNow()
            val status = chatHistorySyncService.status.value
            _uiState.update {
                it.copy(
                    isSyncingChatNow = false,
                    googleAccountEmail = status.accountEmail ?: it.googleAccountEmail,
                    chatSyncState = status.state.name,
                    chatSyncDetail = status.detail.ifBlank { it.chatSyncDetail },
                )
            }
        }
    }

    fun performConnectorAction(action: ConnectorAction) {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _uiState.update { it.copy(isPerformingAction = true, testResult = null, error = null) }
            try {
                val result = connector.performAction(action)
                _uiState.update {
                    it.copy(isPerformingAction = false, testResult = result)
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isPerformingAction = false, error = e.message) }
            }
        }
    }

    fun testConnection() {
        val connector = registry.find(uiState.value.connectorId.orEmpty()) ?: return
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
            _uiState.update { it.copy(isConfiguring = true, configResult = null, error = null) }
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

    fun syncHubProjects() {
        val connector = registry.find("vm-hub") as? HubConnector ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncingHub = true, testResult = null) }
            val res = connector.syncProjects()
            _uiState.update {
                it.copy(
                    isSyncingHub = false,
                    testResult = when (res) {
                        is VmResult.Success -> ConnectorResult(true, "Synced ${res.value} X-Brain workspaces & tasks")
                        is VmResult.Failure -> ConnectorResult(false, null, res.error.displayText())
                    },
                )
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
        viewModelScope.launch {
            val result = connector.disconnect()
            val refreshed = connector.status()
            _uiState.update {
                it.copy(
                    status = refreshed,
                    configResult = result,
                    testResult = null,
                )
            }
        }
    }
}
