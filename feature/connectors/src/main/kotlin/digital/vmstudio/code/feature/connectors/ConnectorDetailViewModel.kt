package digital.vmstudio.code.feature.connectors

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val isConfiguring: Boolean = false,
    val isTesting: Boolean = false,
    val testResult: ConnectorResult? = null,
    val configResult: ConnectorResult? = null,
    val error: String? = null,
)

/** User-facing configuration fields for a connector. */
data class ConnectorConfigField(
    val key: String,
    val label: String,
    val placeholder: String = "",
    val isSecret: Boolean = false,
    val defaultValue: String = "",
)

@HiltViewModel
class ConnectorDetailViewModel @Inject constructor(
    private val registry: ConnectorRegistry,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConnectorDetailUiState())
    val uiState: StateFlow<ConnectorDetailUiState> = _uiState.asStateFlow()

    fun load(connectorId: String) {
        val connector = registry.find(connectorId) ?: return
        _uiState.update {
            it.copy(
                connectorId = connector.info.id,
                connectorName = connector.info.name,
                description = connector.info.description,
                category = connector.info.category.name,
                status = connector.status,
                capabilities = connector.info.capabilities.map { it.name },
            )
        }
        viewModelScope.launch {
            val status = connector.status()
            _uiState.update { it.copy(status = status) }
        }
    }

    fun testConnection() {
        val connector = registry.find(uiState.value.connectorId ?: "") ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isTesting = true, testResult = null) }
            val result = connector.testConnection()
            _uiState.update {
                it.copy(
                    isTesting = false,
                    testResult = result,
                    status = if (result.success) ConnectorStatus.CONNECTED else ConnectorStatus.ERROR,
                )
            }
        }
    }

    fun configure(settings: Map<String, String>) {
        val connector = registry.find(uiState.value.connectorId ?: "") ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfiguring = true, configResult = null) }
            val result = connector.configure(settings)
            _uiState.update {
                it.copy(
                    isConfiguring = false,
                    configResult = result,
                    status = if (result.success) ConnectorStatus.CONNECTED else ConnectorStatus.ERROR,
                )
            }
        }
    }

    fun disconnect() {
        val connector = registry.find(uiState.value.connectorId ?: "") ?: return
        viewModelScope.launch {
            val result = connector.disconnect()
            _uiState.update {
                it.copy(
                    status = ConnectorStatus.DISCONNECTED,
                    configResult = result,
                )
            }
        }
    }

    fun clearResults() {
        _uiState.update { it.copy(testResult = null, configResult = null, error = null) }
    }
}
