package digital.vmstudio.code.feature.connectors

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Ui state for the connectors list screen. */
data class ConnectorsListUiState(
    val connectors: List<ConnectorListItem> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
)

/** A connector as shown in the list. */
data class ConnectorListItem(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val status: ConnectorStatus,
    val isConfigured: Boolean,
    val capabilities: List<String>,
)

@HiltViewModel
class ConnectorsListViewModel @Inject constructor(
    private val registry: ConnectorRegistry,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConnectorsListUiState())
    val uiState: StateFlow<ConnectorsListUiState> = _uiState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            val connectors = registry.connectors
            val items = connectors.map { connector ->
                ConnectorListItem(
                    id = connector.info.id,
                    name = connector.info.name,
                    category = connector.info.category.name,
                    description = connector.info.description,
                    status = connector.status,
                    isConfigured = connector.status != ConnectorStatus.NOT_CONFIGURED,
                    capabilities = connector.info.capabilities.map { it.name },
                )
            }
            _uiState.update {
                it.copy(
                    connectors = items,
                    isLoading = false,
                )
            }
        }
    }
}
