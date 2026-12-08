package digital.vmstudio.code.feature.connectors

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    val hasOneClickOAuth: Boolean,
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
            try {
                val items = coroutineScope {
                    registry.connectors.map { connector ->
                        async {
                            val liveStatus = runCatching { connector.status() }
                                .getOrDefault(ConnectorStatus.ERROR)
                            ConnectorListItem(
                                id = connector.info.id,
                                name = connector.info.name,
                                category = connector.info.category.name.replace('_', ' '),
                                description = connector.info.description,
                                status = liveStatus,
                                isConfigured = liveStatus != ConnectorStatus.NOT_CONFIGURED,
                                hasOneClickOAuth = connector.info.primaryOAuthLabel != null,
                                capabilities = connector.info.capabilities.map { cap -> cap.name.replace('_', ' ') },
                            )
                        }
                    }.awaitAll()
                }
                _uiState.update {
                    it.copy(
                        connectors = items,
                        isLoading = false,
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = e.message ?: "Failed to load connectors",
                    )
                }
            }
        }
    }
}
