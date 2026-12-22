package digital.vmstudio.code.feature.ai

import android.net.Uri
import digital.vmstudio.code.core.ai.background.BackgroundRun
import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import digital.vmstudio.code.core.ai.omniroute.OmniRouteModels
import digital.vmstudio.code.core.ai.provider.AiProviderHealth
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubTreeItem
import digital.vmstudio.code.core.project.Project

/** SavedStateHandle argument keys */
const val ARG_SERVER_ID = "serverId"
const val ARG_CONVERSATION_ID = "conversationId"
const val ARG_PATH = "path"
const val ARG_INITIAL_PROMPT = "initialPrompt"

/** Streaming/background constants */
internal const val STREAMING_ID = "__streaming__"

/** One rendered entry in the transcript. */
sealed interface TranscriptItem {
    val id: String

    data class UserPrompt(override val id: String, val text: String) : TranscriptItem

    data class AssistantText(override val id: String, val text: String) : TranscriptItem

    /** The reply as it is still being generated. */
    data class StreamingText(override val id: String, val text: String) : TranscriptItem

    data class Reasoning(override val id: String, val text: String) : TranscriptItem

    data class ToolCall(
        override val id: String,
        val name: String,
        val summary: String,
        val affectedPath: String?,
        val isRunning: Boolean,
        val isPendingApproval: Boolean = false,
        val isError: Boolean = false,
        val output: String? = null,
        val isReverted: Boolean = false,
    ) : TranscriptItem

    data class Diagnostic(
        override val id: String,
        val text: String,
        val isStderr: Boolean,
    ) : TranscriptItem

    data class RunSummary(
        override val id: String,
        val durationMillis: Long,
        val costUsd: Double,
        val inputTokens: Long,
        val outputTokens: Long,
        val isError: Boolean,
    ) : TranscriptItem

    data class SubagentRun(
        override val id: String,
        val subagentId: String,
        val role: String,
        val prompt: String,
        val isRunning: Boolean,
        val summary: String? = null,
        val isError: Boolean = false,
    ) : TranscriptItem

    data class Failure(override val id: String, val error: VmError) : TranscriptItem
}

data class QueuedMessage(
    val id: String,
    val prompt: String,
    val attachments: List<Uri> = emptyList(),
)

data class AgentChatUiState(
    val serverId: String? = null,
    val workingDirectory: String = "",
    val transcript: List<TranscriptItem> = emptyList(),
    val isRunning: Boolean = false,
    val permissionMode: AgentPermissionMode = AgentPermissionMode.ACCEPT_EDITS,
    val health: AiProviderHealth? = null,
    val isCheckingHealth: Boolean = false,
    val conversationId: String? = null,
    /** Present once a run reports one; enables continuing rather than starting cold. */
    val providerSessionId: String? = null,
    /** Detached runs for this project, as the server reports them. */
    val backgroundRuns: List<BackgroundRun> = emptyList(),
    val isStartingBackgroundRun: Boolean = false,
    /**
     * Set when a detached run has just started and the watcher should begin.
     *
     * Carried in state rather than started here directly: the service lives in the
     * app module, and a feature module must not depend on it.
     */
    val watchServerId: String? = null,
    val initialPrompt: String? = null,
    val error: VmError? = null,
    val availableProjects: List<Project> = emptyList(),
    val selectedModel: String = "",
    /** The OmniRoute gateway's available models. */
    val omniModels: OmniRouteModels = OmniRouteModels(),
    val isSyncingModels: Boolean = false,
    val discoveredGitRepos: List<digital.vmstudio.code.core.git.DiscoveredGitRepo> = emptyList(),
    val isDiscoveringGitRepos: Boolean = false,
    val gitDiscoveryError: VmError? = null,
    val githubRepositories: List<GitHubRepository> = emptyList(),
    val isLoadingGithubRepositories: Boolean = false,
    val isGithubConnected: Boolean = false,
    val isAuthenticatingGithub: Boolean = false,
    val githubUsername: String? = null,
    val githubError: VmError? = null,
    val githubImportingRepo: String? = null,
    val availableServers: List<ChatServerOption> = emptyList(),
    val queuedMessages: List<QueuedMessage> = emptyList(),
    val clusterNodes: List<digital.vmstudio.code.core.project.ClusterNode> = emptyList(),
    val clusterReachability: Map<String, digital.vmstudio.code.core.project.NodePhoneReachability> = emptyMap(),
    val isRefreshingCluster: Boolean = false,
    val xServerInfoByNode: Map<String, String> = emptyMap(),
    val xServerBusyNodeId: String? = null,
    val hasXServerToken: Boolean = false,
    val githubFileTree: List<GitHubTreeItem> = emptyList(),
    val isLoadingGithubFileTree: Boolean = false,
    val squadPreset: digital.vmstudio.code.core.ai.model.AgentSquadPreset = digital.vmstudio.code.core.ai.model.AgentSquadPreset.FULL_STACK,
    val chatBubbleColorHex: String? = null,
    val antigravitySessions: List<digital.vmstudio.code.core.ai.antigravity.AntigravitySessionSummary> = emptyList(),
    val isLoadingAntigravitySessions: Boolean = false,
    val activeAntigravitySessionId: String? = null,
    /** New: Track tools awaiting user approval for HITL policy enforcement. */
    val pendingToolCalls: Map<String, TranscriptItem.ToolCall> = emptyMap(),

) {
    /**
     * Claude Code runs on a server, in a folder. A gateway model needs neither: with
     * no project it is a general chat, like the Claude app's.
     */
    val canRun: Boolean
        get() = selectedModel.isNotBlank() && (!isRunning || queuedMessages.isNotEmpty()) && (health == null || health?.isAvailable == true)

    /** Whether the user can send/queue a message right now. */
    val canAcceptInput: Boolean
        get() = selectedModel.isNotBlank() && (health == null || health?.isAvailable == true)

    /** A server and folder are chosen; tools and Claude Code have somewhere to work. */
    val hasProject: Boolean
        get() = workingDirectory.isNotBlank() &&
            (serverId != null || workingDirectory.startsWith("/github/") || workingDirectory.startsWith("/vmhub/"))

    val isResuming: Boolean get() = providerSessionId != null

    val totalTokens: Long
        get() = transcript.filterIsInstance<TranscriptItem.RunSummary>()
            .sumOf { it.inputTokens + it.outputTokens }

    val totalCostUsd: Double
        get() = transcript.filterIsInstance<TranscriptItem.RunSummary>()
            .sumOf { it.costUsd }
}

data class ChatServerOption(
    val id: String,
    val name: String,
    val target: String,
    val host: String = "",
)
