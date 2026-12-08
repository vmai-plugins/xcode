package digital.vmstudio.code

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.net.NetworkMonitor
import digital.vmstudio.code.core.common.preferences.ThemePreference
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.ssh.selection.ServerSelectionResolver
import digital.vmstudio.code.core.ui.theme.ThemeMode
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
    preferencesRepository: UserPreferencesRepository,
    networkMonitor: NetworkMonitor,
    serverRepository: digital.vmstudio.code.core.ssh.repository.ServerRepository,
    connectionManager: digital.vmstudio.code.core.ssh.connection.SshConnectionManager,
    serverSelectionResolver: ServerSelectionResolver,
) : ViewModel() {

    init {
        viewModelScope.launch {
            try {
                // 1. Immediately seed the sovereign VPS node if not present so UI never starts empty
                val currentServers = serverRepository.servers.first()
                if (currentServers.none { it.host == digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_HOST || it.host.contains("vmstudio", ignoreCase = true) }) {
                    val defaultDraft = digital.vmstudio.code.core.ssh.model.ServerDraft(
                        id = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_ID,
                        name = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_NAME,
                        host = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_HOST,
                        port = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_PORT.toString(),
                        username = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_USER,
                        authMethod = digital.vmstudio.code.core.database.entity.SshAuthMethod.PRIVATE_KEY,
                        privateKeyPem = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_PRIVATE_KEY,
                        environment = digital.vmstudio.code.core.database.entity.ServerEnvironment.PRODUCTION,
                    )
                    val saved = serverRepository.save(defaultDraft)
                    if (saved is digital.vmstudio.code.core.common.result.VmResult.Success) {
                        preferencesRepository.setAutoConnectServerId(saved.value.id)
                    }
                }

                // Cloud synchronization is explicit from the Connectors/Projects screens.
                // Startup must not provision servers or perform remote Hub operations.
                val currentPrefs = preferencesRepository.preferences.first()
                if (currentPrefs.vpsAutoConnectEnabled) {
                    val servers = serverRepository.servers.first()
                    val targetServerId = serverSelectionResolver.select(
                        servers = servers,
                        autoConnectServerId = currentPrefs.autoConnectServerId,
                    ).server?.id

                    if (targetServerId != null) {
                        connectionManager.session(targetServerId)
                    }
                }
            } catch (_: Throwable) {
                // Background auto-sync and auto-connect failure is non-fatal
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
