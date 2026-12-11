package digital.vmstudio.code.feature.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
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
    val queuedCount: Int = 0,
    val workspace: ConversationWorkspace? = null,
) {
    val isActive: Boolean get() = isRunning || queuedCount > 0
    val isRemoteWorkspace: Boolean
        get() = !RemoteFileSystem.isLocalServer(serverId) ||
            (serverId == "github" || serverId == "vmhub" || serverId == "drive") ||
            workingDirectory?.let { it.startsWith("/github/") || it.startsWith("/vmhub/") } == true
}

data class ConversationWorkspace(
    val name: String,
    val serverId: String,
    val path: String,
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
    projectRepository: ProjectRepository,
) : ViewModel() {

    private val error = MutableStateFlow<VmError?>(null)

    init {
        syncWithHubInternal(force = false)
    }

    val uiState: StateFlow<AgentConversationsUiState> = combine(
        conversations.observeConversations(),
        combine(executionCoordinator.runningConversations, executionCoordinator.queuedRuns, ::Pair),
        projectRepository.observeAll(),
        userPreferences.preferences.map { it.chatColors },
        error,
    ) { list, (runningSet, queues), projects, colors, currentError ->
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
                queuedCount = queues[conversation.id]?.size ?: 0,
                workspace = findConversationWorkspace(conversation.serverId, conversation.workingDirectory, projects),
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

internal fun findConversationWorkspace(serverId: String?, workingDirectory: String?, projects: List<Project>): ConversationWorkspace? {
    val directory = workingDirectory?.trim()?.replace('\\', '/')?.trimEnd('/').orEmpty()
    if (directory.isBlank() || directory == "/workspace") return null
    val target = serverId?.takeIf { it.isNotBlank() } ?: RemoteFileSystem.LOCAL_SERVER_ID
    val project = projects.asSequence()
        .filter { (it.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID) == target }
        .map { it to it.remotePath.replace('\\', '/').trimEnd('/') }
        .filter { (_, root) -> root.isNotBlank() && (directory == root || directory.startsWith("$root/")) }
        .maxByOrNull { (_, root) -> root.length }
        ?.first
    return ConversationWorkspace(
        name = project?.name?.takeIf { it.isNotBlank() } ?: directory.substringAfterLast('/'),
        serverId = target,
        path = project?.remotePath ?: directory,
    )
}
