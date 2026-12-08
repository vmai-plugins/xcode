package digital.vmstudio.code

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.net.NetworkMonitor
import digital.vmstudio.code.core.common.preferences.ThemePreference
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.ssh.connection.SshConnectionState
import digital.vmstudio.code.core.ssh.selection.ServerSelectionResolver
import digital.vmstudio.code.core.ui.theme.ThemeMode
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface MainUiState {
    /** Preferences have not loaded yet; the splash screen stays up. */
    data object Loading : MainUiState

    data class Ready(
        val preferences: UserPreferences,
        val isOnline: Boolean,
    ) : MainUiState {
        val themeMode: ThemeMode
            get() = when (preferences.themePreference) {
                ThemePreference.SYSTEM -> ThemeMode.SYSTEM
                ThemePreference.LIGHT -> ThemeMode.LIGHT
                ThemePreference.DARK -> ThemeMode.DARK
            }
    }
}

@HiltViewModel
class MainViewModel @Inject constructor(
    private val preferencesRepository: UserPreferencesRepository,
    private val networkMonitor: NetworkMonitor,
    private val serverRepository: digital.vmstudio.code.core.ssh.repository.ServerRepository,
    private val connectionManager: digital.vmstudio.code.core.ssh.connection.SshConnectionManager,
    private val serverSelectionResolver: ServerSelectionResolver,
) : ViewModel() {

    init {
        ensureAutoConnect()
        viewModelScope.launch {
            // Reconnect automatically whenever connectivity comes back or switches Wi-Fi <-> 5G
            networkMonitor.isOnline
                .drop(1)
                .filter { it }
                .collect { ensureAutoConnect() }
        }
    }

    fun ensureAutoConnect() {
        viewModelScope.launch {
            try {
                // 1. Ensure the primary sovereign VPS node is seeded
                val currentServers = serverRepository.servers.first()
                if (currentServers.none { it.host == UserPreferences.SOVEREIGN_VPS_HOST || it.host.contains("vmstudio", ignoreCase = true) }) {
                    val defaultDraft = digital.vmstudio.code.core.ssh.model.ServerDraft(
                        id = UserPreferences.SOVEREIGN_VPS_ID,
                        name = UserPreferences.SOVEREIGN_VPS_NAME,
                        host = UserPreferences.SOVEREIGN_VPS_HOST,
                        port = UserPreferences.SOVEREIGN_VPS_PORT.toString(),
                        username = UserPreferences.SOVEREIGN_VPS_USER,
                        authMethod = digital.vmstudio.code.core.database.entity.SshAuthMethod.PRIVATE_KEY,
                        privateKeyPem = UserPreferences.SOVEREIGN_VPS_PRIVATE_KEY,
                        environment = digital.vmstudio.code.core.database.entity.ServerEnvironment.PRODUCTION,
                    )
                    val saved = serverRepository.save(defaultDraft)
                    if (saved is digital.vmstudio.code.core.common.result.VmResult.Success) {
                        preferencesRepository.setAutoConnectServerId(saved.value.id)
                    }
                }

                val currentPrefs = preferencesRepository.preferences.first()
                if (currentPrefs.vpsAutoConnectEnabled) {
                    val servers = serverRepository.servers.first()
                    val targetServerId = serverSelectionResolver.select(
                        servers = servers,
                        autoConnectServerId = currentPrefs.autoConnectServerId,
                    ).server?.id ?: return@launch

                    val currentState = connectionManager.states.value[targetServerId]
                    if (currentState !is SshConnectionState.Connected && currentState !is SshConnectionState.Connecting) {
                        connectionManager.session(targetServerId)
                    }
                }
            } catch (_: Throwable) {
                // Background auto-connect failure is non-fatal
            }
        }
    }

    val uiState: StateFlow<MainUiState> = combine(
        preferencesRepository.preferences,
        networkMonitor.isOnline,
    ) { preferences, online ->
        MainUiState.Ready(preferences = preferences, isOnline = online)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = MainUiState.Loading,
    )
}
