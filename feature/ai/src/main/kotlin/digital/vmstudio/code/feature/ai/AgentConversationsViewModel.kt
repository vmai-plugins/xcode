package digital.vmstudio.code.feature.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A stored conversation, as the list needs it. */
data class ConversationSummary(
    val id: String,
    val title: String,
    val workingDirectory: String?,
    val serverId: String?,
    val updatedAtMillis: Long,
    val totalTokens: Long,
    /** Present when the backend can continue this conversation rather than restart. */
    val isResumable: Boolean,
    val isRunning: Boolean = false,
)

data class AgentConversationsUiState(
    val conversations: List<ConversationSummary> = emptyList(),
    val chatColors: Map<String, String> = emptyMap(),
    val isLoading: Boolean = true,
    val error: VmError? = null,
)

/**
 * Lists past agent conversations.
 *
 * This exists because the transcript was already being persisted with the provider's
 * resume id and nothing ever read it back: leaving the chat lost the conversation,
 * and `--resume` only worked within a single visit to the screen.
 */
@HiltViewModel
class AgentConversationsViewModel @Inject constructor(
    private val conversations: AgentConversationRepository,
    private val projectHubClient: digital.vmstudio.code.core.project.VmProjectHubClient,
    private val userPreferences: digital.vmstudio.code.core.common.preferences.UserPreferencesRepository,
    private val executionCoordinator: AgentExecutionCoordinator,
) : ViewModel() {

    private val error = MutableStateFlow<VmError?>(null)

    init {
        syncWithHubInternal(force = false)
    }

    val uiState: StateFlow<AgentConversationsUiState> = combine(
        conversations.observeConversations(),
        executionCoordinator.runningConversations,
        userPreferences.preferences.map { it.chatColors },
        error,
    ) { list, runningSet, colors, currentError ->
        val summaries = list.map { conversation ->
            ConversationSummary(
                id = conversation.id,
                title = conversation.title,
                workingDirectory = conversation.workingDirectory,
                serverId = conversation.serverId,
                updatedAtMillis = conversation.updatedAtMillis,
                totalTokens = conversation.promptTokens + conversation.completionTokens,
                isResumable = conversation.isResumable,
                isRunning = conversation.id in runningSet,
            )
        }
        AgentConversationsUiState(
            conversations = summaries,
            chatColors = colors,
            isLoading = false,
            error = currentError,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AgentConversationsUiState(),
    )

    fun syncWithHub() {
        syncWithHubInternal(force = true)
    }

    private fun syncWithHubInternal(force: Boolean) {
        viewModelScope.launch {
            when (val res = projectHubClient.syncAllChatsFromServer(force = force)) {
                is VmResult.Failure -> error.value = res.error
                is VmResult.Success -> Unit
            }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                projectHubClient.deleteChatFromServer(id)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                digital.vmstudio.code.core.common.log.VmLog.w(
                    digital.vmstudio.code.core.common.log.LogCategory.AI,
                    "AgentConversationsVM",
                    "Delete chat from server failed",
                    e,
                )
            }
            when (val result = conversations.delete(id)) {
                is VmResult.Failure -> error.value = result.error
                is VmResult.Success -> Unit
            }
        }
    }

    fun rename(id: String, title: String) {
        viewModelScope.launch {
            when (val result = conversations.rename(id, title)) {
                is VmResult.Failure -> error.value = result.error
                is VmResult.Success -> Unit
            }
        }
    }

    fun updateColor(id: String, hex: String?) {
        viewModelScope.launch {
            userPreferences.setChatColor(id, hex)
        }
    }

    fun dismissError() {
        error.value = null
    }
}
