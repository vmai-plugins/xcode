package digital.vmstudio.code.feature.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.ai.repository.AgentTaskRepository
import digital.vmstudio.code.core.ai.repository.TaskRunStatus
import digital.vmstudio.code.core.ai.omniroute.agent.ToolApprovalGate
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.ssh.repository.ServerRepository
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
    val projectName: String? = null,
    val workspaceBranch: String? = null,
    val runStatus: String? = null,
)

data class AgentConversationsUiState(
    val conversations: List<ConversationSummary> = emptyList(),
    val chatColors: Map<String, String> = emptyMap(),
    val isLoading: Boolean = true,
    val error: VmError? = null,
    val serverNames: Map<String, String> = emptyMap(),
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
    tasks: AgentTaskRepository,
    approvals: ToolApprovalGate,
    projects: ProjectRepository,
    servers: ServerRepository,
) : ViewModel() {

    private val error = MutableStateFlow<VmError?>(null)

    init {
        syncWithHubInternal(force = false)
    }

    val uiState: StateFlow<AgentConversationsUiState> = combine(
        conversations.observeConversations(),
        combine(executionCoordinator.runningConversations, approvals.pending, tasks.observeAll(), ::Triple),
        userPreferences.preferences.map { it.chatColors },
        error,
        combine(projects.observeAll(), servers.servers, ::Pair),
    ) { list, (runningSet, pending, taskHistory), colors, currentError, (savedProjects, savedServers) ->
        val projectNames = savedProjects.associate { (it.serverId to it.remotePath) to it.name }
        val latestTasks = taskHistory.asSequence()
            .filter { it.conversationId != null }
            .sortedByDescending { it.createdAtMillis }
            .distinctBy { it.conversationId }
            .associateBy { it.conversationId }
        val summaries = list.map { conversation ->
            val running = conversation.id in runningSet
            val needsApproval = running && executionCoordinator.getActiveRunSnapshot(conversation.id)
                ?.runningTools.orEmpty().any { it.toolUseId in pending || "tool-${it.toolUseId}" in pending }
            val runStatus = when {
                needsApproval -> "Needs approval"
                running -> "Running"
                else -> when (latestTasks[conversation.id]?.status) {
                    TaskRunStatus.COMPLETED -> "Completed"
                    TaskRunStatus.FAILED -> "Failed"
                    TaskRunStatus.CANCELLED -> "Stopped"
                    TaskRunStatus.RUNNING -> "Interrupted"
                    null -> null
                }
            }
            ConversationSummary(
                id = conversation.id,
                title = conversation.title,
                workingDirectory = conversation.workingDirectory,
                serverId = conversation.serverId,
                updatedAtMillis = conversation.updatedAtMillis,
                totalTokens = conversation.promptTokens + conversation.completionTokens,
                isResumable = conversation.isResumable,
                isRunning = running,
                workspaceBranch = conversation.workspaceBranch,
                runStatus = runStatus,
                projectName = projectNames[conversation.serverId to conversation.workingDirectory],
            )
        }
        AgentConversationsUiState(
            conversations = summaries,
            chatColors = colors,
            isLoading = false,
            error = currentError,
            serverNames = savedServers.associate { it.id to it.name },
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
            when (val downloaded = projectHubClient.syncAllChatsFromServer(force = force)) {
                is VmResult.Failure -> error.value = downloaded.error
                is VmResult.Success -> when (val uploaded = if (force) projectHubClient.syncAllChatsToServer() else VmResult.Success(Unit)) {
                    is VmResult.Failure -> error.value = uploaded.error
                    is VmResult.Success -> error.value = null
                }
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
