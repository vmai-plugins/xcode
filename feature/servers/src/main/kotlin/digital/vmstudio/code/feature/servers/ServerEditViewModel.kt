package digital.vmstudio.code.feature.servers

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.database.entity.SshAuthMethod
import digital.vmstudio.code.core.ssh.connection.SshConnectionManager
import digital.vmstudio.code.core.ssh.model.ServerDraft
import digital.vmstudio.code.core.ssh.model.ServerField
import digital.vmstudio.code.core.ssh.model.ServerValidation
import digital.vmstudio.code.core.ssh.model.ServerValidator
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class ServerPreset {
    CLOUD_VPS,
    PHONE_VPS,
    WINDOWS_PC,
    MAC_LINUX_PC,
}

data class ServerEditUiState(
    val draft: ServerDraft = ServerDraft(),
    val selectedPreset: ServerPreset = ServerPreset.CLOUD_VPS,
    val isEditing: Boolean = false,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val isTesting: Boolean = false,
    val testSuccessMessage: String? = null,
    /** Populated only after the first save attempt, so the form is not hostile. */
    val validation: ServerValidation = ServerValidation(),
    val showValidation: Boolean = false,
    val saveError: VmError? = null,
    val savedServerId: String? = null,
) {
    fun errorFor(field: ServerField): VmError.Validation? =
        if (showValidation) validation[field] else null
}

@HiltViewModel
class ServerEditViewModel @Inject constructor(
    private val serverRepository: ServerRepository,
    private val connectionManager: SshConnectionManager,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val serverId: String? = savedStateHandle[ARG_SERVER_ID]
    private var temporaryCreatedServerId: String? = null

    private val _uiState = MutableStateFlow(ServerEditUiState(isEditing = serverId != null))
    val uiState: StateFlow<ServerEditUiState> = _uiState.asStateFlow()

    init {
        serverId?.let(::loadExisting)
    }

    private fun loadExisting(id: String) {
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            when (val result = serverRepository.draftFor(id)) {
                is VmResult.Success -> _uiState.update {
                    it.copy(draft = result.value, isLoading = false)
                }
                is VmResult.Failure -> _uiState.update {
                    it.copy(isLoading = false, saveError = result.error)
                }
            }
        }
    }

    fun updateDraft(transform: (ServerDraft) -> ServerDraft) {
        _uiState.update { state ->
            val updated = transform(state.draft)
            state.copy(
                draft = updated,
                // Once the user has seen errors, revalidate live so fixing a field
                // clears its message immediately.
                validation = if (state.showValidation) {
                    ServerValidator.validate(updated)
                } else {
                    state.validation
                },
                saveError = null,
            )
        }
    }

    fun setName(value: String) = updateDraft { it.copy(name = value) }

    fun setHost(value: String) = updateDraft { it.copy(host = value) }

    fun setPort(value: String) = updateDraft { it.copy(port = value.filter(Char::isDigit)) }

    fun setUsername(value: String) = updateDraft { it.copy(username = value) }

    fun setAuthMethod(value: SshAuthMethod) = updateDraft { draft ->
        draft.copy(
            authMethod = value,
            // Switching method invalidates any previously stored secret, so the
            // user must supply the new one rather than silently keeping the old.
            retainExistingSecret = draft.retainExistingSecret && value == draft.authMethod,
        )
    }

    fun setPassword(value: String) = updateDraft {
        it.copy(password = value, retainExistingSecret = false)
    }

    fun setPrivateKey(value: String) = updateDraft {
        it.copy(privateKeyPem = value, retainExistingSecret = false)
    }

    fun setPassphrase(value: String) = updateDraft {
        it.copy(passphrase = value, retainExistingSecret = false)
    }

    fun setEnvironment(value: ServerEnvironment) = updateDraft { it.copy(environment = value) }

    fun applyPreset(preset: ServerPreset) {
        _uiState.update { it.copy(selectedPreset = preset) }
        when (preset) {
            ServerPreset.PHONE_VPS -> updateDraft { draft ->
                val cfg = digital.vmstudio.code.core.common.format.PhoneVpsConfig
                draft.copy(
                    name = if (draft.name.isBlank() || draft.name.startsWith("Cloud") || draft.name.startsWith("Personal") || draft.name.startsWith("Linux") || draft.name.startsWith("Server")) cfg.DEFAULT_NAME else draft.name,
                    host = if (draft.host.isBlank()) cfg.HOST else draft.host,
                port = if (draft.host.isBlank() || cfg.isPhoneVpsHost(draft.host)) cfg.PORT.toString() else draft.port.ifBlank { "22" },
                    preferredShell = cfg.DEFAULT_SHELL,
                    defaultDirectory = if (draft.defaultDirectory.isBlank() || draft.defaultDirectory == "/root" || draft.defaultDirectory.contains(":")) cfg.DEFAULT_HOME else draft.defaultDirectory,
                    environment = ServerEnvironment.DEVELOPMENT,
                )
            }
            ServerPreset.WINDOWS_PC -> updateDraft { draft ->
                draft.copy(
                    name = if (draft.name.isBlank() || draft.name.startsWith("Linux") || draft.name.startsWith("Server")) "Personal PC (Windows)" else draft.name,
                    preferredShell = "powershell.exe",
                    defaultDirectory = if (draft.defaultDirectory.isBlank() || draft.defaultDirectory.startsWith("/")) "D:\\Dev" else draft.defaultDirectory,
                    environment = ServerEnvironment.DEVELOPMENT,
                    port = if (draft.port.isBlank()) "22" else draft.port,
                )
            }
            ServerPreset.MAC_LINUX_PC -> updateDraft { draft ->
                draft.copy(
                    name = if (draft.name.isBlank() || draft.name.startsWith("Linux") || draft.name.startsWith("Personal PC")) "Personal Laptop (Mac/Linux)" else draft.name,
                    preferredShell = "/bin/zsh",
                    defaultDirectory = if (draft.defaultDirectory.isBlank() || draft.defaultDirectory.contains(":")) "~/Dev" else draft.defaultDirectory,
                    environment = ServerEnvironment.DEVELOPMENT,
                    port = if (draft.port.isBlank()) "22" else draft.port,
                )
            }
            ServerPreset.CLOUD_VPS -> updateDraft { draft ->
                draft.copy(
                    name = if (draft.name.isBlank() || draft.name.startsWith("Personal")) "Cloud Linux VPS" else draft.name,
                    preferredShell = "",
                    defaultDirectory = if (draft.defaultDirectory.contains(":")) "/root" else draft.defaultDirectory,
                    environment = ServerEnvironment.PRODUCTION,
                    port = if (draft.port.isBlank()) "22" else draft.port,
                )
            }
        }
    }

    fun setPreferredShell(value: String) = updateDraft { it.copy(preferredShell = value) }

    fun setDefaultDirectory(value: String) = updateDraft { it.copy(defaultDirectory = value) }

    fun setGitLocation(value: String) = updateDraft { it.copy(gitLocation = value) }

    fun setLlmModel(value: String) = updateDraft { it.copy(llmModel = value) }

    fun setNotes(value: String) = updateDraft { it.copy(notes = value) }

    fun setConnectTimeout(value: String) = updateDraft {
        it.copy(connectTimeoutSeconds = value.filter(Char::isDigit))
    }

    fun setKeepAlive(value: String) = updateDraft {
        it.copy(keepAliveSeconds = value.filter(Char::isDigit))
    }

    fun testConnection() {
        val current = _uiState.value
        val validation = ServerValidator.validate(current.draft)
        if (!validation.isValid) {
            _uiState.update { it.copy(validation = validation, showValidation = true, testSuccessMessage = null) }
            return
        }

        _uiState.update { it.copy(isTesting = true, saveError = null, testSuccessMessage = null) }
        viewModelScope.launch {
            val isNewServer = current.draft.id == null
            when (val saveResult = serverRepository.save(current.draft)) {
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isTesting = false, saveError = saveResult.error) }
                }
                is VmResult.Success -> {
                    val server = saveResult.value
                    if (isNewServer) temporaryCreatedServerId = server.id
                    when (val sessionResult = connectionManager.reconnect(server.id)) {
                        is VmResult.Success -> {
                            val info = sessionResult.value.serverInfo
                            val details = listOfNotNull(
                                info.operatingSystem,
                                info.architecture,
                                info.shell.takeIf { it.isNotBlank() }?.let { "shell: $it" },
                            ).joinToString(", ")
                            _uiState.update {
                                it.copy(
                                    isTesting = false,
                                    testSuccessMessage = "Connection successful! " + if (details.isNotBlank()) "($details)" else "",
                                    draft = it.draft.copy(id = server.id),
                                )
                            }
                        }
                        is VmResult.Failure -> {
                            if (isNewServer) {
                                serverRepository.delete(server.id)
                                temporaryCreatedServerId = null
                            }
                            _uiState.update {
                                it.copy(
                                    isTesting = false,
                                    saveError = sessionResult.error,
                                    draft = if (isNewServer) it.draft.copy(id = null) else it.draft.copy(id = server.id),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun save() {
        val current = _uiState.value
        val validation = ServerValidator.validate(current.draft)
        if (!validation.isValid) {
            _uiState.update { it.copy(validation = validation, showValidation = true) }
            return
        }

        _uiState.update { it.copy(isSaving = true, saveError = null) }
        viewModelScope.launch {
            val result = serverRepository.save(current.draft)
            // An open connection still uses the old host, user and key; drop it so
            // the next use connects with what was just saved.
            if (result is VmResult.Success && serverId != null) connectionManager.disconnect(serverId)
            when (result) {
                is VmResult.Success -> {
                    temporaryCreatedServerId = null
                    _uiState.update {
                        // Clear secret fields from UI state the moment they are stored:
                        // ViewModel state survives configuration changes and can be
                        // captured in a heap dump.
                        it.copy(
                            isSaving = false,
                            savedServerId = result.value.id,
                            draft = it.draft.copy(
                                password = "",
                                privateKeyPem = "",
                                passphrase = "",
                            ),
                        )
                    }
                }
                is VmResult.Failure -> _uiState.update {
                    it.copy(isSaving = false, saveError = result.error)
                }
            }
        }
    }

    fun consumeSaved() {
        temporaryCreatedServerId = null
        _uiState.update { it.copy(savedServerId = null) }
    }

    fun dismissError() {
        _uiState.update { it.copy(saveError = null) }
    }

    override fun onCleared() {
        temporaryCreatedServerId?.let { tempId ->
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching { connectionManager.disconnect(tempId) }
                serverRepository.delete(tempId)
            }
        }
        // Best-effort scrub of any secret still held in the draft.
        _uiState.update {
            it.copy(draft = it.draft.copy(password = "", privateKeyPem = "", passphrase = ""))
        }
        super.onCleared()
    }

    companion object {
        const val ARG_SERVER_ID = "serverId"
    }
}
