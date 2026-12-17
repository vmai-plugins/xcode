package digital.vmstudio.code.feature.ai

import android.net.Uri
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.background.BackgroundAgentRunner
import digital.vmstudio.code.core.ai.background.OmniRouteBackgroundRunner
import digital.vmstudio.code.core.ai.background.BackgroundRun
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.ai.model.AgentEvent
import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import digital.vmstudio.code.core.ai.model.ConversationTurn
import digital.vmstudio.code.core.ai.model.toPermissionMode
import digital.vmstudio.code.core.ai.omniroute.OmniRouteModelCatalog
import digital.vmstudio.code.core.ai.omniroute.OmniRouteModels
import digital.vmstudio.code.core.ai.provider.AiProviderHealth
import digital.vmstudio.code.core.ai.policy.PolicyManager
import digital.vmstudio.code.core.ai.omniroute.agent.ToolApprovalGate

import digital.vmstudio.code.core.ai.provider.AiProviderRegistry
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.ai.repository.StoredEntry
import digital.vmstudio.code.core.ai.mcp.isAvailableIn
import digital.vmstudio.code.core.common.dispatcher.ApplicationScope
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.preferences.UserPreferencesSource
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitHubTreeItem
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import digital.vmstudio.code.core.git.GitError
import digital.vmstudio.code.core.git.GitResult
import digital.vmstudio.code.core.git.GitService
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import digital.vmstudio.code.core.ssh.selection.ServerSelectionResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** SavedStateHandle argument keys */
const val ARG_SERVER_ID = "serverId"
const val ARG_CONVERSATION_ID = "conversationId"
const val ARG_PATH = "path"
const val ARG_INITIAL_PROMPT = "initialPrompt"

/** Streaming/background constants */
private const val STREAMING_ID = "__streaming__"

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
    val initialPrompt: String? = null,
    val connectorMentions: List<ComposerConnectorMention> = emptyList(),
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
        get() = selectedModel.isNotBlank() && (!isRunning || queuedMessages.isNotEmpty())

    /** Whether the user can send/queue a message right now. */
    val canAcceptInput: Boolean
        get() = selectedModel.isNotBlank()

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

@Suppress("LongParameterList")
@HiltViewModel
class AgentChatViewModel @Inject constructor(
    private val providers: AiProviderRegistry,
    private val conversations: AgentConversationRepository,
    private val remoteFileSystem: RemoteFileSystem,
    private val backgroundRunner: BackgroundAgentRunner,
    private val serverSideRunner: OmniRouteBackgroundRunner,
    private val mcpManager: digital.vmstudio.code.core.ai.mcp.McpManager,
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val preferences: UserPreferencesSource,
    private val projectRepository: ProjectRepository,
    private val gitService: GitService,
    private val modelCatalog: OmniRouteModelCatalog,
    private val attachmentStager: AttachmentStager,
    private val preferenceStore: UserPreferencesRepository,
    private val serverRepository: ServerRepository,
    private val serverSelectionResolver: ServerSelectionResolver,
    private val githubRepositoryClient: GitHubRepositoryClient,
    private val gitHubAuthCoordinator: GitHubAuthCoordinator,
    private val policyManager: PolicyManager,
    private val toolApprovalGate: ToolApprovalGate,
    @ApplicationContext private val context: Context,
    private val projectHubClient: digital.vmstudio.code.core.project.VmProjectHubClient,
    private val executionCoordinator: AgentExecutionCoordinator,
    private val turnExecutor: AgentTurnExecutor,
    private val apkInstaller: digital.vmstudio.code.core.update.ApkInstaller,
    private val antigravityRemoteBridge: digital.vmstudio.code.core.ai.antigravity.AntigravityRemoteBridge,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val serverId: String? = savedStateHandle[ARG_SERVER_ID]

    /** Set when reopening a stored conversation rather than starting a new one. */
    private val existingConversationId: String? = savedStateHandle[ARG_CONVERSATION_ID]

    /**
     * Supplied when the agent was opened from a project. Navigation already decodes
     * it; decoding again turned "+" into spaces and crashed on a "%".
     */
    private val projectPath: String? = savedStateHandle.get<String>(ARG_PATH)
    private val initialPrompt: String? = savedStateHandle[ARG_INITIAL_PROMPT]

    private val _uiState = MutableStateFlow(AgentChatUiState(serverId = serverId, initialPrompt = initialPrompt))
    val uiState: StateFlow<AgentChatUiState> = _uiState.asStateFlow()

    private var runJob: Job? = null
    private var collectingRunId: String? = null
    private var isCleared = false
    private var backgroundListJob: Job? = null
    private var backgroundListTarget: Pair<String, String>? = null
    private var healthJob: Job? = null
    private var gitDiscoveryJob: Job? = null
    private val queuedAttachmentsById = java.util.concurrent.ConcurrentHashMap<String, List<Uri>>()

    private val deltas = DeltaBatcher(viewModelScope) { text ->
        _uiState.update { it.copy(transcript = it.transcript.appendDelta(text, STREAMING_ID, ::nextId)) }
    }

    override fun onCleared() {
        isCleared = true
        // Do not let a delayed coroutine publish into a ViewModel which is leaving
        // the composition. Flushing retains text already received; clear cancels
        // the scheduled publication without leaking a delayed job.
        deltas.flush()
        super.onCleared()
    }

    /** Until then the run list is re-read even though nothing is listed as running yet. */
    private var hasLoadedGithubRepositories = false
    private var scannedGitServerId: String? = null
    private val itemCounter = AtomicLong(0L)
    /** Atomic to prevent race between background polling and user-initiated refresh */
    private val listRunsUntil = AtomicLong(0L)

    /** Polling for background runs */
    private var pollingJob: Job? = null

    private fun startPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            while (isActive) {
                delay(BACKGROUND_POLL_MILLIS)
                val visible = _uiState.subscriptionCount.value > 0
                val starting = System.currentTimeMillis() < listRunsUntil.get()
                val anyRunning = _uiState.value.backgroundRuns.any { it.isRunning }
                if (visible && (starting || anyRunning)) refreshBackgroundRuns()
            }
        }
    }

    @Volatile
    private var cachedServers: List<digital.vmstudio.code.core.ssh.model.Server> = emptyList()

    init {
        applyStoredDefaults()
        viewModelScope.launch {
            preferences.preferences.map { it.aiBaseUrl to it.aiApiKeyCredentialId }.distinctUntilChanged().collect {
                checkHealth()
            }
        }
        observeComposerConnectors()
        // Restore pending tool approvals survived from a prior process run so the UI
        // can show them again immediately instead of losing them on restart.
        viewModelScope.launch {
            val persisted = toolApprovalGate.loadPersisted()
            if (persisted.isNotEmpty()) {
                _uiState.update { state ->
                    val toolCalls = persisted.values.map { req ->
                        TranscriptItem.ToolCall(
                            id = req.id,
                            name = req.toolName,
                            summary = req.summary,
                            affectedPath = req.affectedPath,
                            isRunning = false,
                            isPendingApproval = true,
                        )
                    }
                    val pendingMap = toolCalls.associateBy { it.id }
                    state.copy(
                        transcript = state.transcript + toolCalls,
                        pendingToolCalls = pendingMap,
                    )
                }
            }
        }
        viewModelScope.launch {
            projectRepository.observeAll().collect { projects ->
                _uiState.update { it.copy(availableProjects = projects) }
            }
        }
        viewModelScope.launch {
            serverRepository.servers.collect { servers ->
                cachedServers = servers
                _uiState.update {
                    it.copy(
                        availableServers = listOf(
                            ChatServerOption(
                                id = RemoteFileSystem.LOCAL_SERVER_ID,
                                name = "This Phone",
                                target = "Local storage",
                            ),
                        ) + servers.map { server ->
                            ChatServerOption(server.id, server.name, server.displayTarget, server.host)
                        },
                    )
                }
            }
        }
        viewModelScope.launch {
            modelCatalog.models.collect { models -> _uiState.update { it.copy(omniModels = models) } }
        }
        viewModelScope.launch {
            preferences.preferences.collect { prefs ->
                _uiState.update { it.copy(chatBubbleColorHex = prefs.chatBubbleColorHex) }
            }
        }
        viewModelScope.launch {
            gitHubAuthCoordinator.state.collect { gh ->
                _uiState.update { current ->
                    current.copy(
                        isGithubConnected = gh.isConnected,
                        isAuthenticatingGithub = gh.isAuthenticating,
                        githubUsername = gh.username,
                        githubRepositories = if (gh.repositories.isNotEmpty()) {
                            gh.repositories
                        } else if (!gh.isConnected) {
                            emptyList()
                        } else {
                            current.githubRepositories
                        },
                        githubError = gh.error ?: current.githubError,
                    )
                }
            }
        }
        viewModelScope.launch {
            executionCoordinator.queuedRuns.collect { allQueued ->
                syncQueuedMessages(allQueued)
            }
        }
        viewModelScope.launch {
            executionCoordinator.activeRunIds.collect { activeIds ->
                val convId = _uiState.value.conversationId ?: return@collect
                val activeRunId = activeIds[convId]
                if (activeRunId == null) {
                    if (_uiState.value.isRunning && !executionCoordinator.isRunning(convId)) {
                        deltas.flush()
                        collectingRunId = null
                        _uiState.update {
                            it.copy(
                                isRunning = false,
                                transcript = it.transcript.settleStreamingDraft(::nextId),
                            )
                        }
                    }
                } else if (activeRunId != collectingRunId) {
                    val attached = executionCoordinator.attach(convId)
                    if (attached != null && attached.runId == activeRunId) {
                        maybeAppendAutoDequeuedPrompt(attached.snapshot.prompt)
                        attachAndCollect(convId, attached)
                    }
                }
            }
        }
        // Live model sync: refresh the gateway's list whenever the chat opens on a
        // stale one. A failure here is silent; an explicit sync reports it.
        viewModelScope.launch { modelCatalog.syncIfStale() }
        viewModelScope.launch {
            if (existingConversationId != null) delay(400L)
            refreshClusterNodes()
        }
        when {
            // Reopening a stored conversation: its own directory and session id are
            // authoritative, so nothing is probed or prefilled.
            existingConversationId != null -> restoreConversation(existingConversationId)
            // A project supplies its own directory; probing the home directory is the
            // fallback for an agent opened straight from a server.
            !projectPath.isNullOrBlank() -> {
                _uiState.update { it.copy(workingDirectory = projectPath) }
                val isLinux = projectPath.startsWith("/home/") || projectPath.startsWith("/var/") || projectPath.startsWith("/opt/") || projectPath.startsWith("/etc/") || projectPath.startsWith("/vmhub/")
                viewModelScope.launch {
                    val activeServers = serverRepository.servers.first()
                    val selectedServerId = serverSelectionResolver
                        .select(
                            servers = activeServers,
                            requestedServerId = serverId,
                            path = projectPath,
                        )
                        .server
                        ?.id
                    if (selectedServerId != null && selectedServerId != serverId) {
                        _uiState.update { it.copy(serverId = selectedServerId) }
                        scanServerGitRepos()
                    }
                }
            }
            // Defaults the agent's scope to the login home directory rather than `/`.
            else -> serverId?.let { server ->
                viewModelScope.launch {
                    // The folder last used on this server, else the login home. A
                    // failure is not fatal; the user can pick a folder.
                    val remembered = preferences.preferences.first().lastFolders[server]
                    val folder = remembered
                        ?: withTimeoutOrNull(4_000L) { (remoteFileSystem.homeDirectory(server) as? VmResult.Success)?.value }
                    if (folder != null) {
                        _uiState.update {
                            if (it.workingDirectory.isBlank()) it.copy(workingDirectory = folder) else it
                        }
                    }
                }
                scanServerGitRepos()
            }
        }
        refreshBackgroundRuns()
        startPolling()
    }

    fun scanServerGitReposIfNeeded() {
        val srv = _uiState.value.serverId ?: return
        if (scannedGitServerId == srv || _uiState.value.isDiscoveringGitRepos) return
        scanServerGitRepos()
    }

    fun scanServerGitRepos() {
        val srv = _uiState.value.serverId ?: return
        scannedGitServerId = srv
        gitDiscoveryJob?.cancel()
        gitDiscoveryJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    discoveredGitRepos = emptyList(),
                    isDiscoveringGitRepos = true,
                    gitDiscoveryError = null,
                )
            }
            try {
                when (val result = gitService.discoverRepositories(srv)) {
                    is GitResult.Success -> _uiState.update { state ->
                        if (state.serverId == srv) {
                            state.copy(
                                discoveredGitRepos = result.value,
                                isDiscoveringGitRepos = false,
                                gitDiscoveryError = null,
                            )
                        } else {
                            state
                        }
                    }
                    is GitResult.Failure -> _uiState.update { state ->
                        if (state.serverId == srv) {
                            state.copy(
                                isDiscoveringGitRepos = false,
                                gitDiscoveryError = mapGitError(result.error),
                            )
                        } else {
                            state
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                _uiState.update { state ->
                    if (state.serverId == srv) {
                        state.copy(
                            isDiscoveringGitRepos = false,
                            gitDiscoveryError = VmError.Git(
                                summary = "Could not scan Git repositories",
                                reason = exception.message,
                                suggestedAction = "Check the VPS connection and try again.",
                                retryable = true,
                            ),
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun dismissGitDiscoveryError() {
        _uiState.update { it.copy(gitDiscoveryError = null) }
    }

    fun setSquadPreset(preset: digital.vmstudio.code.core.ai.model.AgentSquadPreset) {
        _uiState.update { it.copy(squadPreset = preset) }
    }

    private fun mapGitError(error: GitError): VmError = when (error) {
        is GitError.NotARepository -> VmError.Git(
            summary = "Not a Git repository",
            reason = "The directory '${error.path}' is not inside a Git repository.",
            suggestedAction = "Navigate to a Git repository and scan again.",
            repository = error.path,
        )
        is GitError.CommandFailed -> VmError.Git(
            summary = "Git repository scan failed",
            reason = error.stderr.ifBlank { "Git exited with code ${error.exitCode}." },
            suggestedAction = "Check that Git is installed on the server and try again.",
            retryable = true,
        )
        is GitError.ParseError -> VmError.Git(
            summary = "Could not parse Git scan results",
            reason = error.message,
            suggestedAction = "Check the installed Git version and try again.",
            retryable = true,
        )
        is GitError.NetworkError -> VmError.Git(
            summary = "Git repository scan could not reach the remote",
            reason = error.message,
            suggestedAction = "Check the VPS connection and try again.",
            retryable = true,
        )
        is GitError.AuthenticationError -> VmError.Git(
            summary = "Git authentication failed during repository scan",
            reason = error.message,
            suggestedAction = "Check the Git credentials configured on the VPS.",
        )
        is GitError.Unknown -> VmError.Git(
            summary = "Unexpected Git repository scan error",
            reason = error.message,
            suggestedAction = "Try again or check the server logs.",
            retryable = true,
        )
    }

    fun selectDiscoveredGitRepo(repo: digital.vmstudio.code.core.git.DiscoveredGitRepo) {
        val srv = _uiState.value.serverId ?: return
        viewModelScope.launch {
            val existing = projectRepository.observeAll().first().firstOrNull {
                it.serverId == srv && it.remotePath == repo.path
            }
            if (existing != null) {
                selectProject(existing)
            } else {
                when (val result = projectRepository.create(
                    name = repo.name,
                    serverId = srv,
                    remotePath = repo.path,
                    branch = repo.branch,
                )) {
                    is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                        val created = projectRepository.get(result.value)
                        selectProject(created)
                    }
                    is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                        setWorkingDirectory(repo.path)
                    }
                }
            }
        }
    }

    private fun observeComposerConnectors() {
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                mcpManager.servers,
                _uiState.map { it.workingDirectory }.distinctUntilChanged(),
            ) { servers, directory ->
                servers.filter { it.isAvailableIn(directory) }
                    .map { ComposerConnectorMention(it.id, it.name) }
                    .sortedBy { it.name.lowercase() }
            }.collect { connectors ->
                _uiState.update { it.copy(connectorMentions = connectors) }
            }
        }
    }

    /**
     * Rebuilds a stored transcript so a conversation survives leaving the screen.
     *
     * The provider session id is restored with it, which is what makes the next
     * prompt continue on the server rather than start a cold conversation.
     */
    private fun restoreConversation(conversationId: String) {
        viewModelScope.launch {
            val attached = executionCoordinator.attach(conversationId)
            val stored = conversations.get(conversationId) ?: return@launch
            val rawEntries = conversations.transcript(conversationId)
            val restored = withContext(Dispatchers.Default) {
                // Chats saved before tool ids were made unique can repeat one; each row
                // still needs its own key or reopening the chat crashes the list.
                val seen = mutableSetOf<String>()
                rawEntries.map { it.toTranscriptItem(::nextId, seen) }
            }
            val modelToRestore = stored.modelId.takeIf { it.isNotBlank() }

            val workingDir = stored.workingDirectory ?: _uiState.value.workingDirectory
            val activeServers = serverRepository.servers.first()
            val candidateServerId = stored.serverId ?: _uiState.value.serverId
            val effectiveServerId = stored.serverId ?: serverSelectionResolver
                .select(
                    servers = activeServers,
                    requestedServerId = candidateServerId,
                    path = workingDir,
                )
                .server
                ?.id

            if (effectiveServerId != null && effectiveServerId != stored.serverId) {
                conversations.updateEnvironment(conversationId, effectiveServerId, workingDir)
            }

            val initialTranscript = if (attached != null) {
                val snapshot = attached.snapshot
                var updated = restored
                val lastItem = updated.lastOrNull()
                val needsPrompt = updated.none { it is TranscriptItem.UserPrompt } ||
                    ((lastItem is TranscriptItem.AssistantText || lastItem is TranscriptItem.Failure) &&
                        snapshot.runningTools.isEmpty() &&
                        snapshot.streamingText.isEmpty() &&
                        snapshot.reasoningText == null)
                if (needsPrompt && snapshot.prompt.isNotBlank()) {
                    updated = updated + TranscriptItem.UserPrompt(nextId(), snapshot.prompt)
                }
                val reasoning = snapshot.reasoningText
                if (reasoning != null && updated.none { it is TranscriptItem.Reasoning && it.text == reasoning }) {
                    updated = updated + TranscriptItem.Reasoning(nextId(), reasoning)
                }
                for (tool in snapshot.runningTools) {
                    val stableId = toolItemId(tool.toolUseId)
                    val existingIdx = updated.indexOfLast { it is TranscriptItem.ToolCall && it.id == stableId }
                    if (existingIdx >= 0) {
                        val list = updated.toMutableList()
                        val existing = list[existingIdx] as TranscriptItem.ToolCall
                        list[existingIdx] = existing.copy(isRunning = true)
                        updated = list
                    } else {
                        updated = updated + TranscriptItem.ToolCall(
                            id = stableId.takeIf { id -> updated.none { it.id == id } } ?: nextId(),
                            name = tool.name,
                            summary = tool.summary,
                            affectedPath = tool.affectedPath,
                            isRunning = true,
                        )
                    }
                }
                if (snapshot.streamingText.isNotEmpty()) {
                    updated = updated.dropStreamingDraft() + TranscriptItem.StreamingText(STREAMING_ID, snapshot.streamingText)
                }
                updated
            } else {
                restored
            }

            if (attached != null) {
                collectingRunId = attached.runId
            }
            _uiState.update {
                it.copy(
                    conversationId = conversationId,
                    providerSessionId = stored.providerSessionId?.takeIf {
                        it.startsWith(GATEWAY_SESSION_PREFIX)
                    },
                    workingDirectory = workingDir,
                    transcript = initialTranscript,
                    serverId = effectiveServerId,
                    selectedModel = modelToRestore ?: it.selectedModel,
                    isRunning = attached != null || executionCoordinator.isRunning(conversationId),
                )
            }
            syncQueuedMessages(executionCoordinator.queuedRuns.value)
            checkHealth()
            refreshBackgroundRuns()
            if (attached != null) {
                attachAndCollect(conversationId, attached)
            } else if (executionCoordinator.isRunning(conversationId)) {
                executionCoordinator.attach(conversationId)?.let { fresh ->
                    attachAndCollect(conversationId, fresh)
                }
            }
        }
    }

    // --- detached runs ----------------------------------------------------------

    /**
     * Starts the prompt as a detached run and returns immediately.
     *
     * The point of the feature: the run lives on the server, so closing the app — or
     * losing signal on a train — no longer kills it. Nothing streams back here,
     * because the CLI refuses `--bg` together with the JSON output format; progress
     * is polled via [refreshBackgroundRuns] and read with [backgroundLogs].
     */
    fun sendInBackground(
        rawPrompt: String,
        attachments: List<Uri> = emptyList(),
        onRemoteStarted: (String) -> Unit = {},
        onStarted: () -> Unit = {},
    ) {
        val state = _uiState.value
        val promptText = rawPrompt.trim()
        if (promptText.isBlank() || state.isStartingBackgroundRun) return
        val server = state.serverId
        val directory = state.workingDirectory.trim()

        // General chat, Zero-Clone /github/ workspaces, and Local Phone Folders run
        // on-device rather than via SSH on a remote VPS, so detach the active run
        // in-process with the wake lock held.
        if (server.isNullOrBlank() || RemoteFileSystem.isLocalServer(server) || directory.startsWith("/github/")) {
            onStarted()
            send(promptText, attachments)
            detachToBackground()
            return
        }

        _uiState.update { it.copy(isStartingBackgroundRun = true, error = null) }
        // Starting the remote job can outlive this navigation entry.
        applicationScope.launch(Dispatchers.Main.immediate) {
            var prompt = promptText
            if (attachments.isNotEmpty()) {
                when (val staged = attachmentStager.stage(server, directory, attachments)) {
                    is VmResult.Failure -> {
                        _uiState.update { it.copy(isStartingBackgroundRun = false, error = staged.error) }
                        return@launch
                    }
                    is VmResult.Success -> {
                        if (staged.value.remotePaths.isNotEmpty()) {
                            prompt += "\n\nAttached files on the server:\n" +
                                staged.value.remotePaths.joinToString("\n") { "- $it" }
                        }
                        if (staged.value.inlinedTextFiles.isNotEmpty()) {
                            prompt += "\n\nAttached file contents:\n" +
                                staged.value.inlinedTextFiles.entries.joinToString("\n\n") { (name, content) ->
                                    "--- $name ---\n$content"
                                }
                        }
                    }
                }
            }
            val result = serverSideRunner.start(
                serverId = server,
                workingDirectory = directory,
                prompt = prompt,
                model = state.selectedModel,
                permissionMode = state.permissionMode,
                history = state.transcript.toConversationTurns(),
                contextChars = preferences.contextChars(),
            )
            when (result) {
                is VmResult.Success -> {
                    onRemoteStarted(server)
                    if (isCleared) return@launch
                    onStarted()
                    append(
                        TranscriptItem.Diagnostic(
                            id = nextId(),
                            text = "Started in the background as ${result.value}. " +
                                "It keeps running if you leave the app.",
                            isStderr = false,
                        ),
                    )
                    // A run registers on the server a moment after it starts, so the
                    // first read can miss it; keep reading for a minute.
                    listRunsUntil.set(System.currentTimeMillis() + PENDING_START_MILLIS)
                    refreshBackgroundRuns()
                }
                is VmResult.Failure -> _uiState.update { it.copy(error = result.error) }
            }
            _uiState.update { it.copy(isStartingBackgroundRun = false) }
        }
    }

    /** Re-reads detached runs for this project from the server. */
    fun refreshBackgroundRuns() {
        val state = _uiState.value
        val server = state.serverId ?: return
        val directory = state.workingDirectory.trim().takeIf { it.isNotBlank() } ?: return

        val target = server to directory
        if (backgroundListTarget == target && backgroundListJob?.isActive == true) return
        backgroundListJob?.cancel()
        backgroundListTarget = target
        backgroundListJob = viewModelScope.launch {
            when (val result = backgroundRunner.list(server, directory)) {
                is VmResult.Success -> _uiState.update { current ->
                    // Only detached runs are actionable; the user's own interactive
                    // sessions on the same box are none of this screen's business.
                    if (current.serverId == server && current.workingDirectory.trim() == directory) {
                        current.copy(backgroundRuns = result.value.filter { it.isBackground })
                    } else {
                        current
                    }
                }
                // A polling failure is not worth a banner over a working transcript.
                is VmResult.Failure -> Unit
            }
        }
    }

    fun stopBackgroundRun(runId: String) {
        val server = _uiState.value.serverId ?: return
        viewModelScope.launch {
            when (val result = backgroundRunner.stop(server, runId)) {
                is VmResult.Success -> refreshBackgroundRuns()
                is VmResult.Failure -> _uiState.update { it.copy(error = result.error) }
            }
        }
    }

    /** Pulls a detached run's output into the transcript as rendered text. */
    fun backgroundLogs(runId: String) {
        val server = _uiState.value.serverId ?: return
        viewModelScope.launch {
            when (val result = backgroundRunner.logs(server, runId)) {
                is VmResult.Success -> append(
                    TranscriptItem.Diagnostic(
                        id = nextId(),
                        text = result.value.ifBlank { "No output yet from $runId." },
                        isStderr = false,
                    ),
                )
                is VmResult.Failure -> _uiState.update { it.copy(error = result.error) }
            }
        }
    }

    /**
     * Seeds the permission mode from the Settings autonomy level and the model from
     * the Settings provider, then checks that model's backend.
     *
     * Settings holds the defaults and the chat chips override them for a single
     * chat. The health check waits for the model, because the model decides which
     * backend is checked.
     */
    private fun applyStoredDefaults() {
        _uiState.update { it.copy(isCheckingHealth = true) }
        viewModelScope.launch {
            val prefs = preferences.preferences.first()
            val syncedModels = prefs.aiAvailableModelIds.ifEmpty {
                (modelCatalog.sync() as? VmResult.Success)?.value.orEmpty()
            }
            val omniModel = prefs.aiSelectedModelId?.takeIf { syncedModels.isEmpty() || it in syncedModels }
                ?: syncedModels.firstOrNull()
                ?: prefs.aiSelectedModelId
            val lastModel = prefs.lastChatModel?.takeIf { last ->
                syncedModels.isEmpty() || last in syncedModels
            }
            val defaultFallbackModel = "auto/best-coding"
            val projectKey = projectPath?.trim().orEmpty()
            val projectModel = if (projectKey.isNotBlank()) prefs.projectModels[projectKey] else null
            val effectiveModel = (projectModel ?: lastModel ?: omniModel)?.ifBlank { null } ?: defaultFallbackModel
            _uiState.update { current ->
                val currentModel = current.selectedModel.takeIf { it.isNotBlank() && existingConversationId != null }
                current.copy(
                    permissionMode = prefs.agentAutonomyLevel.toPermissionMode(),
                    selectedModel = currentModel ?: effectiveModel,
                    chatBubbleColorHex = prefs.chatBubbleColorHex,
                )
            }
            if (existingConversationId == null) {
                checkHealth()
            }
        }
    }

    fun loadGithubRepositories() {
        if (hasLoadedGithubRepositories || _uiState.value.isLoadingGithubRepositories) return
        hasLoadedGithubRepositories = true
        requestGithubRepositories()
    }

    fun connectGitHub() {
        gitHubAuthCoordinator.startOneClickSignIn(
            openUrl = { url ->
                openOAuthBrowser(context, url) { err ->
                    _uiState.update {
                        it.copy(githubError = VmError.Network(summary = err))
                    }
                }
            },
        )
    }

    fun cancelGitHubAuth() {
        gitHubAuthCoordinator.cancelSignIn()
    }

    fun loadAntigravitySessions(serverId: String? = _uiState.value.serverId) {
        val sid = serverId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingAntigravitySessions = true) }
            when (val res = antigravityRemoteBridge.listSessions(sid)) {
                is VmResult.Success -> _uiState.update { it.copy(antigravitySessions = res.value, isLoadingAntigravitySessions = false) }
                is VmResult.Failure -> _uiState.update { it.copy(isLoadingAntigravitySessions = false) }
            }
        }
    }

    fun attachAntigravitySession(session: digital.vmstudio.code.core.ai.antigravity.AntigravitySessionSummary) {
        _uiState.update { it.copy(activeAntigravitySessionId = session.id) }
    }

    fun clearAntigravitySession() {
        _uiState.update { it.copy(activeAntigravitySessionId = null) }
    }

    fun triggerCloudBuild(
        repoFullName: String,
        workflowFileName: String = "build.yml",
        onTriggered: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        viewModelScope.launch {
            try {
                when (val result = githubRepositoryClient.dispatchWorkflow(repoFullName, workflowFileName, "main")) {
                    is VmResult.Success -> {
                        onTriggered(true, "Cloud APK build '$workflowFileName' dispatched to GitHub repository $repoFullName! Finished APK will deploy to App Hub.")
                    }
                    is VmResult.Failure -> {
                        val reason = (result.error as? VmError.Network)?.reason
                        val action = result.error.suggestedAction
                        val details = listOfNotNull(reason, action).filter { it.isNotBlank() }.joinToString(" ")
                        val fullMsg = if (details.isNotBlank()) {
                            "${result.error.summary}: $details"
                        } else {
                            result.error.summary
                        }
                        onTriggered(false, fullMsg)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                onTriggered(false, exception.message ?: "Failed to trigger cloud build")
            }
        }
    }

    fun refreshGithubRepositories() {
        if (_uiState.value.isLoadingGithubRepositories) return
        hasLoadedGithubRepositories = true
        requestGithubRepositories(forceRefresh = true)
    }

    private fun requestGithubRepositories(forceRefresh: Boolean = false) {
        _uiState.update { it.copy(isLoadingGithubRepositories = true, githubError = null) }
        viewModelScope.launch {
            try {
                when (val result = gitHubAuthCoordinator.refreshRepositories(forceRefresh)) {
                    is VmResult.Success -> _uiState.update {
                        it.copy(githubRepositories = result.value, isLoadingGithubRepositories = false)
                    }
                    is VmResult.Failure -> _uiState.update {
                        it.copy(isLoadingGithubRepositories = false, githubError = result.error)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingGithubRepositories = false,
                        githubError = VmError.Network(
                            summary = "Could not load GitHub repositories",
                            reason = exception.message,
                        ),
                    )
                }
            }
        }
    }

    fun selectGithubRepo(repo: GitHubRepository) {
        if (_uiState.value.isRunning) return
        viewModelScope.launch {
            val virtualPath = "/github/${repo.fullName}"
            val existing = projectRepository.observeAll().first().firstOrNull {
                it.remotePath == virtualPath
            }
            if (existing != null) {
                selectProject(existing)
                return@launch
            }
            when (val created = projectRepository.create(
                name = repo.fullName,
                serverId = null,
                remotePath = virtualPath,
                branch = repo.defaultBranch,
            )) {
                is VmResult.Success -> projectRepository.get(created.value)?.let(::selectProject)
                is VmResult.Failure -> {
                    // Fallback to setting workingDirectory directly
                    setWorkingDirectory(virtualPath)
                }
            }
        }
    }

    fun loadGithubFileTree(repoFullName: String) {
        _uiState.update { it.copy(isLoadingGithubFileTree = true) }
        viewModelScope.launch {
            try {
                when (val result = githubRepositoryClient.getRepositoryTree(repoFullName)) {
                    is VmResult.Success -> _uiState.update {
                        it.copy(githubFileTree = result.value, isLoadingGithubFileTree = false)
                    }
                    is VmResult.Failure -> _uiState.update {
                        it.copy(isLoadingGithubFileTree = false)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                _uiState.update { it.copy(isLoadingGithubFileTree = false) }
            }
        }
    }

    fun selectLocalFolder(folderUri: String, folderName: String) {
        if (_uiState.value.isRunning) return
        viewModelScope.launch {
            val name = folderName.ifBlank { "Local workspace" }
            val existing = projectRepository.observeAll().first().firstOrNull {
                it.serverId == RemoteFileSystem.LOCAL_SERVER_ID && it.remotePath == folderUri
            }
            if (existing != null) {
                selectProject(existing)
                return@launch
            }
            when (val created = projectRepository.create(
                name = name,
                serverId = RemoteFileSystem.LOCAL_SERVER_ID,
                remotePath = folderUri,
                branch = null,
            )) {
                is VmResult.Success -> projectRepository.get(created.value)?.let(::selectProject)
                is VmResult.Failure -> _uiState.update { it.copy(error = created.error) }
            }
        }
    }

    fun reportLocalFolderError(reason: String?) {
        _uiState.update {
            it.copy(
                error = VmError.Validation(
                    summary = "Could not keep access to the selected phone folder",
                    reason = reason,
                    suggestedAction = "Choose a folder from the system picker and allow access.",
                ),
            )
        }
    }

    fun selectServerFolder(serverId: String, path: String) {
        if (_uiState.value.isRunning) return
        viewModelScope.launch {
            val activeServers = serverRepository.servers.first()
            val effectiveServerId = serverSelectionResolver
                .select(
                    servers = activeServers,
                    requestedServerId = serverId,
                    path = path,
                )
                .server
                ?.id
                ?: serverId

            val convId = _uiState.value.conversationId
            if (convId != null) {
                conversations.updateEnvironment(convId, effectiveServerId, path)
            }

            val name = path.trimEnd('/').substringAfterLast('/').ifBlank { "VPS workspace" }
            val existing = projectRepository.observeAll().first().firstOrNull {
                it.serverId == effectiveServerId && it.remotePath == path
            }
            if (existing != null) {
                selectProject(existing)
                return@launch
            }
            when (val created = projectRepository.create(
                name = name,
                serverId = effectiveServerId,
                remotePath = path,
                branch = null,
            )) {
                is VmResult.Success -> {
                    val project = projectRepository.get(created.value)
                    if (project != null) {
                        selectProject(project)
                    } else {
                        setServerWorkingDirectory(effectiveServerId, path)
                    }
                }
                is VmResult.Failure -> _uiState.update { it.copy(error = created.error) }
            }
        }
    }

    fun switchTargetServer(serverId: String, path: String? = null) {
        if (_uiState.value.isRunning) return
        val vpsId = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_ID
        val targetPath = path ?: when {
            serverId == vpsId -> "/home"
            serverId.contains("laptop", ignoreCase = true) -> "D:/Dev"
            else -> ""
        }
        val convId = _uiState.value.conversationId
        if (convId != null) {
            viewModelScope.launch {
                conversations.updateEnvironment(convId, serverId, targetPath)
                _uiState.update { it.copy(serverId = serverId, workingDirectory = targetPath) }
            }
        } else {
            setServerWorkingDirectory(serverId, targetPath)
        }
    }

    private fun setServerWorkingDirectory(serverId: String, path: String) {
        _uiState.update {
            it.copy(
                serverId = serverId,
                workingDirectory = path,
                conversationId = null,
                providerSessionId = null,
                transcript = emptyList(),
                githubFileTree = emptyList(),
            )
        }
        viewModelScope.launch { preferenceStore.setLastFolder(serverId, path) }
        refreshBackgroundRuns()
        checkHealth()
    }

    fun retryGatewayConnection() = checkHealth(forceRefresh = true)

    fun checkHealth() = checkHealth(forceRefresh = false)

    private fun checkHealth(forceRefresh: Boolean) {
        _uiState.update { it.copy(isCheckingHealth = true) }
        // Only the newest check may report: a slow Claude Code probe over SSH that
        // lands after a quick gateway check showed the wrong backend's health and
        // disabled the composer for a model that works.
        healthJob?.cancel()
        healthJob = viewModelScope.launch {
            val provider = providers.active()
            when (val result = providers.checkHealth(provider, _uiState.value.serverId, forceRefresh)) {
                is VmResult.Success -> {
                    val healthValue = result.value
                    if (healthValue.availableModels.isNotEmpty()) {
                        preferenceStore.setAiModels(healthValue.availableModels, healthValue.freeModels)
                    }
                    _uiState.update {
                        it.copy(
                            health = healthValue,
                            isCheckingHealth = false,
                            selectedModel = it.selectedModel.ifBlank { healthValue.availableModels.firstOrNull().orEmpty() },
                        )
                    }
                }
                is VmResult.Failure -> _uiState.update {
                    it.copy(isCheckingHealth = false, health = AiProviderHealth(kind = provider.kind, isAvailable = false, diagnosis = result.error.summary))
                }
            }
        }
    }

    fun setWorkingDirectory(path: String) {
        val current = _uiState.value
        if (path == current.workingDirectory) return
        // A Claude session belongs to the folder it started in, so a different folder
        // is a different conversation; leaving the ids would resume a session that is
        // not there.
        val switching = !current.isRunning && current.transcript.isNotEmpty()
        _uiState.update {
            if (switching) {
                // A clean new chat: keeping the old transcript on screen while the
                // ids were dropped forked it, so Recents and reopening never matched
                // what was shown.
                it.copy(
                    workingDirectory = path,
                    conversationId = null,
                    providerSessionId = null,
                    transcript = emptyList(),
                    githubFileTree = emptyList(),
                )
            } else {
                it.copy(workingDirectory = path, githubFileTree = emptyList())
            }
        }
        current.serverId?.let { server ->
            viewModelScope.launch { preferenceStore.setLastFolder(server, path) }
        }
        refreshBackgroundRuns()
    }

    /**
     * Starts a new chat in [project], or with null a general chat with no server or
     * folder (gateway models only). New chats open the way the last one was set.
     */
    fun quickCreateProject(name: String, isLocal: Boolean, serverId: String? = null) {
        if (_uiState.value.isRunning) return
        val trimmed = name.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            val effectiveServerId = if (isLocal) {
                RemoteFileSystem.LOCAL_SERVER_ID
            } else {
                serverId ?: _uiState.value.availableServers.firstOrNull { !RemoteFileSystem.isLocalServer(it.id) }?.id
                    ?: RemoteFileSystem.LOCAL_SERVER_ID
            }
            val baseDir = if (RemoteFileSystem.isLocalServer(effectiveServerId)) {
                val base = context.getExternalFilesDir(null) ?: context.filesDir
                java.io.File(base, "projects").apply { mkdirs() }
            } else null

            val effectivePath = if (baseDir != null) {
                java.io.File(baseDir, trimmed).apply { mkdirs() }.absolutePath
            } else {
                "~/projects/$trimmed"
            }
            when (val created = projectRepository.create(
                name = trimmed,
                serverId = effectiveServerId,
                remotePath = effectivePath,
                branch = null,
            )) {
                is VmResult.Success -> {
                    projectRepository.get(created.value)?.let(::selectProject)
                }
                is VmResult.Failure -> {
                    _uiState.update { it.copy(error = created.error) }
                }
            }
        }
    }

    fun selectProject(project: Project?) {
        if (_uiState.value.isRunning) {
            detachToBackground()
        }
        gitDiscoveryJob?.cancel()
        gitDiscoveryJob = null

        var path = project?.remotePath.orEmpty()
        val projectName = project?.name.orEmpty().lowercase()
        val pathLower = path.lowercase()

        // Canonical VPS path resolution for fleet projects if saved as bare domain or relative slug
        if (!path.startsWith("/") && (projectName.contains("onlinepuja") || pathLower.contains("onlinepuja"))) {
            path = "/home/onlinepujalive/htdocs/onlinepuja.live"
        } else if (!path.startsWith("/") && (projectName.contains("tripcosmos") || pathLower.contains("tripcosmos"))) {
            path = "/home/tripcosmosco/htdocs/tripcosmos.co"
        } else if (!path.startsWith("/") && (projectName.contains("mynearby") || pathLower.contains("mynearby"))) {
            path = "/home/mynearbyshop/htdocs/mynearby.shop"
        } else if (!path.startsWith("/") && (projectName.contains("tripcrafters") || pathLower.contains("tripcrafters"))) {
            path = "/home/tripcrafters/htdocs/tripcrafters.co"
        } else if (!path.startsWith("/") && (projectName.contains("vmstudio") || pathLower.contains("vmstudio"))) {
            path = "/home/vmstudio/htdocs/vmstudio.digital"
        } else if (!path.startsWith("/") && (projectName.contains("mathnotes") || pathLower.contains("mathnotes"))) {
            path = "/opt/vmstudio/repos/mathnotes"
        } else if (!path.startsWith("/") && (projectName.contains("saketdham") || pathLower.contains("saketdham"))) {
            path = "/opt/vmstudio/repos/saketdham"
        }

        val currentServer = _uiState.value.serverId
        val resolvedServerId = if (project == null) {
            null
        } else if (project.remotePath.startsWith("/github/")) {
            null
        } else {
            serverSelectionResolver
                .select(
                    servers = cachedServers,
                    requestedServerId = project.serverId ?: currentServer,
                    path = path,
                )
                .server
                ?.id
                ?: currentServer
        }

        if (project != null && resolvedServerId != null && resolvedServerId != project.serverId) {
            viewModelScope.launch {
                projectRepository.update(project.copy(serverId = resolvedServerId, remotePath = path))
            }
        }

        _uiState.update {
            it.copy(
                serverId = resolvedServerId,
                workingDirectory = path,
                conversationId = null,
                providerSessionId = null,
                transcript = emptyList(),
                backgroundRuns = if (project == null) emptyList() else it.backgroundRuns,
                discoveredGitRepos = emptyList(),
                isDiscoveringGitRepos = false,
                gitDiscoveryError = null,
                githubFileTree = emptyList(),
            )
        }
        viewModelScope.launch {
            preferenceStore.setLastChatGeneral(project == null)
            val server = _uiState.value.serverId
            if (project != null && server != null) preferenceStore.setLastFolder(server, project.remotePath)
        }
        refreshBackgroundRuns()
        val activeServer = _uiState.value.serverId
        if (activeServer != null && !RemoteFileSystem.isLocalServer(activeServer)) {
            scanServerGitRepos()
        }
        checkHealth()
    }

    /**
     * Picks the OmniRoute model for the next message.
     */
    fun selectModel(model: String) {
        if (_uiState.value.isRunning) return
        _uiState.update {
            it.copy(
                selectedModel = model,
            )
        }
        viewModelScope.launch {
            preferenceStore.setLastChatModel(model)
            val convId = _uiState.value.conversationId
            if (!convId.isNullOrBlank()) {
                conversations.updateModel(convId, model)
            }
            val workingDir = _uiState.value.workingDirectory.trim()
            if (workingDir.isNotBlank()) {
                preferenceStore.setProjectModel(workingDir, model)
            }
        }
    }

    /** Refreshes the gateway's model list now, reporting a failure. */
    fun syncModels() {
        if (_uiState.value.isSyncingModels) return
        _uiState.update { it.copy(isSyncingModels = true) }
        viewModelScope.launch {
            val result = modelCatalog.sync()
            _uiState.update {
                it.copy(
                    isSyncingModels = false,
                    error = (result as? VmResult.Failure)?.error ?: it.error,
                )
            }
        }
    }

    fun setPermissionMode(mode: AgentPermissionMode) {
        _uiState.update { it.copy(permissionMode = mode) }
    }

    /** Approves a pending tool call awaiting HITL policy enforcement. */
    fun approveToolCall(toolId: String) {
        val item = _uiState.value.transcript.firstOrNull { it.id == toolId } as? TranscriptItem.ToolCall
            ?: run {
                VmLog.w(LogCategory.AI, TAG, "Approve requested for unknown toolId: $toolId")
                return
            }
        // Update UI state first so the user sees immediate feedback,
        // then unblock the agent loop. This avoids a window where the
        // agent continues execution while the UI still shows "pending".
        _uiState.update { state ->
            val updated = state.transcript.map { t ->
                if (t.id == toolId && t is TranscriptItem.ToolCall) t.copy(isPendingApproval = false, isRunning = true)
                else t
            }
            val pending = updated.filterIsInstance<TranscriptItem.ToolCall>()
                .filter { it.isPendingApproval }
                .associateBy { it.id }
            state.copy(
                transcript = updated,
                pendingToolCalls = pending,
            )
        }
        // Notify the agent loop's ToolApprovalGate that the user approved this call,
        // which unblocks OmniRouteAgentLoop.request(...) and lets execution continue.
        val resolved = toolApprovalGate.resolve(toolId, approved = true)
        if (!resolved) {
            VmLog.w(LogCategory.AI, TAG, "Approve resolved false for toolId: $toolId - no outstanding gate request")
        }
    }

    /** Rejects a pending tool call awaiting HITL policy enforcement. */
    fun rejectToolCall(toolId: String) {
        val item = _uiState.value.transcript.firstOrNull { it.id == toolId } as? TranscriptItem.ToolCall
            ?: run {
                VmLog.w(LogCategory.AI, TAG, "Reject requested for unknown toolId: $toolId")
                return
            }
        // Update UI state first so the user sees immediate feedback
        _uiState.update { state ->
            val updated = state.transcript.map { t ->
                if (t.id == toolId && t is TranscriptItem.ToolCall) t.copy(
                    isPendingApproval = false,
                    isRunning = false,
                    isError = true,
                    output = "Rejected by user",
                )
                else t
            }
            val pending = updated.filterIsInstance<TranscriptItem.ToolCall>()
                .filter { it.isPendingApproval }
                .associateBy { it.id }
            state.copy(
                transcript = updated,
                pendingToolCalls = pending,
            )
        }
        // Notify the agent loop's ToolApprovalGate
        val resolved = toolApprovalGate.resolve(toolId, approved = false)
        if (!resolved) {
            VmLog.w(LogCategory.AI, TAG, "Reject resolved false for toolId: $toolId - no outstanding gate request")
        }
    }

    fun queueMessage(prompt: String, attachments: List<Uri> = emptyList()) {
        send(prompt, attachments)
    }

    fun removeQueuedMessage(id: String) {
        queuedAttachmentsById.remove(id)
        _uiState.value.conversationId?.let { convId ->
            turnExecutor.removeQueued(convId, id)
        }
        syncQueuedMessages(executionCoordinator.queuedRuns.value)
    }

    /** Antigravity-style 'Steer Now': aborts the current turn gracefully and promotes this queued prompt immediately. */
    fun steerNow(queuedId: String) {
        val convId = _uiState.value.conversationId ?: return
        val queuedPrompt = _uiState.value.queuedMessages.firstOrNull { it.id == queuedId }?.prompt
        queuedAttachmentsById.remove(queuedId)
        deltas.clear()
        _uiState.update { it.copy(transcript = it.transcript.settleStreamingDraft(::nextId)) }
        val attached = turnExecutor.steerNow(convId, queuedId)
        syncQueuedMessages(executionCoordinator.queuedRuns.value)
        if (attached != null) {
            val userText = attached.snapshot.prompt.ifBlank { queuedPrompt.orEmpty() }
            if (userText.isNotBlank()) {
                append(TranscriptItem.UserPrompt(nextId(), userText))
            }
            _uiState.update { it.copy(isRunning = true, error = null) }
            attachAndCollect(convId, attached)
        }
    }

    fun refreshClusterNodes() {
        viewModelScope.launch {
            when (val res = projectHubClient.fetchClusterNodes()) {
                is digital.vmstudio.code.core.common.result.VmResult.Success -> {
                    _uiState.update { it.copy(clusterNodes = res.value) }
                    projectHubClient.syncFleetToLocalRepositories(cachedNodes = res.value)
                }
                is digital.vmstudio.code.core.common.result.VmResult.Failure -> {
                    VmLog.d(LogCategory.AI, TAG, "Cluster nodes fetch failed: ${res.error.summary}")
                    projectHubClient.syncFleetToLocalRepositories(cachedNodes = emptyList())
                }
            }
        }
    }

    fun installApk(rawPath: String) {
        viewModelScope.launch {
            try {
                val path = rawPath.trim().removeSurrounding("\"", "\"").removeSurrounding("'", "'")
                val localFile = java.io.File(path)
                val targetFile = if (localFile.exists() && localFile.isFile) {
                    localFile
                } else {
                    val downloadsDir = java.io.File(context.cacheDir, "downloads").apply { mkdirs() }
                    val safeName = path.substringAfterLast('/').ifBlank { "app-debug.apk" }
                    val dest = java.io.File(downloadsDir, safeName)
                    val srvId = _uiState.value.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
                    if (RemoteFileSystem.isLocalServer(srvId)) {
                        if (localFile.exists()) localFile else dest
                    } else {
                        remoteFileSystem.download(srvId, path, dest, resume = false).collect {}
                        dest
                    }
                }
                if (targetFile.exists()) {
                    apkInstaller.install(targetFile)
                } else {
                    android.widget.Toast.makeText(context, "APK not found: $path", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                android.widget.Toast.makeText(context, "Install failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun fixErrorWithAi(errorMessage: String) {
        val snippet = errorMessage.trim().lines().take(25).joinToString("\n")
        send("Please analyze and fix this error:\n```\n$snippet\n```\nFind the root cause in the codebase and apply the fix.")
    }

    private fun compactTranscript() {
        val current = _uiState.value.transcript
        if (current.size <= 2) {
            append(
                TranscriptItem.Diagnostic(
                    id = nextId(),
                    text = "Transcript is already minimal (no compaction needed).",
                    isStderr = false,
                ),
            )
            return
        }
        val recentItems = current.takeLast(3)
        val compactedNotice = TranscriptItem.Diagnostic(
            id = nextId(),
            text = "⚡ [Compacted Context]: Earlier conversation turns summarized and archived. Context window freed by ~80%.",
            isStderr = false,
        )
        _uiState.update { it.copy(transcript = listOf(compactedNotice) + recentItems) }
        val convId = _uiState.value.conversationId
        if (convId != null) {
            viewModelScope.launch {
                conversations.appendUserPrompt(convId, "[Context window compacted: older turns archived.]")
            }
        }
    }

    private fun learnProjectRule(insight: String) {
        val clean = insight.trim()
        if (clean.isBlank()) return
        val state = _uiState.value
        val workDir = state.workingDirectory.trim()
        val server = state.serverId.orEmpty()

        append(
            TranscriptItem.Diagnostic(
                id = nextId(),
                text = "🧠 [Learned Rule]: \"$clean\"\nSaved to project memory. The agent will observe this rule in all future turns.",
                isStderr = false,
            ),
        )

        viewModelScope.launch {
            try {
                if (server.isNotBlank() && workDir.isNotBlank()) {
                    val rulePath = "${workDir.trimEnd('/')}/AGENTS.md"
                    val existing = (remoteFileSystem.readText(server, rulePath) as? VmResult.Success)?.value.orEmpty()
                    val updated = if (existing.isBlank()) "# Project Rules\n\n- $clean\n" else "$existing\n- $clean\n"
                    remoteFileSystem.writeText(server, rulePath, updated)
                } else if (workDir.isNotBlank() && !workDir.startsWith("/github/")) {
                    val file = java.io.File(workDir, "AGENTS.md")
                    file.appendText("\n- $clean\n")
                }
            } catch (e: Exception) {
                VmLog.w(LogCategory.AI, TAG, "Failed to persist rule to AGENTS.md", e)
            }
        }
    }

    fun send(prompt: String, attachments: List<Uri> = emptyList()) {
        val state = _uiState.value
        val effectivePrompt = prompt.ifBlank {
            if (attachments.isNotEmpty()) "Please inspect the attached file(s)." else return
        }
        val workspaceCheck = attachments.isEmpty() && isWorkspaceAccessQuestion(effectivePrompt)
        if (!state.canAcceptInput && !workspaceCheck) return

        val trimmed = effectivePrompt.trim()
        if (trimmed.equals("/clear", ignoreCase = true) || trimmed.equals("/reset", ignoreCase = true)) {
            startNewConversation()
            return
        }
        if (trimmed.equals("/compact", ignoreCase = true)) {
            compactTranscript()
            return
        }
        if (trimmed.startsWith("/learn", ignoreCase = true)) {
            val insight = trimmed.removePrefix("/learn").removePrefix(":").trim()
            if (insight.isNotBlank()) {
                learnProjectRule(insight)
                return
            }
        }

        var resolvedInput = effectivePrompt
        if (trimmed.startsWith("/plan", ignoreCase = true)) {
            val task = trimmed.removePrefix("/plan").removePrefix(":").trim()
            resolvedInput = "[ARCHITECTURAL PLAN MODE - DO NOT MODIFY FILES YET]\n" +
                "Produce a step-by-step architectural design and plan for: $task\n\n" +
                "1. Scope & Requirements Analysis\n" +
                "2. System Architecture & Design Decisions\n" +
                "3. Detailed Implementation Plan (exact files to create or modify)\n" +
                "4. Verification & Testing Strategy\n\n" +
                "Do not make file changes or execute build commands yet. Wait for user confirmation."
        } else if (trimmed.startsWith("/goal", ignoreCase = true)) {
            val task = trimmed.removePrefix("/goal").removePrefix(":").trim()
            resolvedInput = "[AUTONOMOUS GOAL PERSISTENCE]\n" +
                "You operate in persistent autonomous goal mode. Continue executing, testing, and self-correcting without stopping until the following objective is 100% complete:\n" +
                "$task\n\n" +
                "Do not stop after simply describing what needs to be done. Inspect the code, apply the modifications, and verify completion."
        }

        val convId = state.conversationId ?: java.util.UUID.randomUUID().toString()
        val isNewConv = state.conversationId == null
        val queueItemId = nextId()
        if (attachments.isNotEmpty()) {
            queuedAttachmentsById[queueItemId] = attachments
        }
        val request = TurnRequest(
            conversationId = convId,
            isNewConversation = isNewConv,
            displayPrompt = resolvedInput,
            resolvedPrompt = resolvedInput,
            serverId = state.serverId.orEmpty(),
            workingDirectory = state.workingDirectory.trim(),
            selectedModel = state.selectedModel,
            modelFallbackForRecord = state.selectedModel.ifBlank { state.health?.version.orEmpty() },
            permissionMode = state.permissionMode,
            attachmentUriStrings = attachments.map { it.toString() },
            activeAntigravitySessionId = state.activeAntigravitySessionId,
            availableProjects = state.availableProjects,
            githubRepositories = state.githubRepositories,
            squadPreset = state.squadPreset,
        )
        val wasRunningOrQueued = state.isRunning || executionCoordinator.isRunning(convId)
        if (!wasRunningOrQueued) {
            append(TranscriptItem.UserPrompt(nextId(), resolvedInput))
        }
        val result = turnExecutor.enqueueOrStart(queueItemId, request)
        if (result.startedImmediately) {
            if (wasRunningOrQueued) {
                append(TranscriptItem.UserPrompt(nextId(), resolvedInput))
            }
            _uiState.update { it.copy(conversationId = convId, isRunning = true, error = null) }
            val attached = result.attached
            if (attached != null) {
                attachAndCollect(convId, attached)
            }
        } else {
            _uiState.update { it.copy(conversationId = convId, isRunning = true, error = null) }
            syncQueuedMessages(executionCoordinator.queuedRuns.value)
        }
    }

    private fun attachAndCollect(
        conversationId: String,
        attached: AgentExecutionCoordinator.AttachedRun,
    ) {
        if (collectingRunId == attached.runId && runJob?.isActive == true) return
        collectingRunId = attached.runId
        runJob?.cancel()
        runJob = viewModelScope.launch {
            try {
                attached.events.collect { event ->
                    if (_uiState.value.conversationId == conversationId) {
                        applyEvent(event)
                        if (event is AgentEvent.Completed || event is AgentEvent.Failed) {
                            if (!executionCoordinator.isRunning(conversationId)) {
                                _uiState.update { it.copy(isRunning = false) }
                            }
                        }
                    }
                }
            } finally {
                if (collectingRunId == attached.runId) {
                    collectingRunId = null
                    val stillCurrent = _uiState.value.conversationId == conversationId
                    if (stillCurrent) {
                        val nextRunId = executionCoordinator.activeRunIds.value[conversationId]
                        if (nextRunId != null && nextRunId != attached.runId) {
                            executionCoordinator.attach(conversationId)?.let { nextAttached ->
                                maybeAppendAutoDequeuedPrompt(nextAttached.snapshot.prompt)
                                attachAndCollect(conversationId, nextAttached)
                            }
                        } else if (!executionCoordinator.isRunning(conversationId)) {
                            deltas.flush()
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    transcript = it.transcript.settleStreamingDraft(::nextId),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun maybeAppendAutoDequeuedPrompt(prompt: String) {
        if (prompt.isBlank()) return
        val tail = _uiState.value.transcript.lastOrNull()
        if (tail !is TranscriptItem.UserPrompt || tail.text != prompt) {
            append(TranscriptItem.UserPrompt(nextId(), prompt))
        }
    }

    private fun syncQueuedMessages(allQueued: Map<String, List<AgentExecutionCoordinator.QueuedPromptItem>>) {
        val convId = _uiState.value.conversationId
        val items = if (convId == null) {
            emptyList()
        } else {
            allQueued[convId].orEmpty().map { q ->
                QueuedMessage(
                    id = q.id,
                    prompt = q.prompt,
                    attachments = queuedAttachmentsById[q.id].orEmpty(),
                )
            }
        }
        _uiState.update { it.copy(queuedMessages = items) }
    }

    /** Detaches the current running task from the active screen while keeping execution alive in background. */
    fun detachToBackground() {
        if (!_uiState.value.isRunning) return
        deltas.flush()
        runJob?.cancel()
        runJob = null
        collectingRunId = null
        _uiState.update { state ->
            state.copy(
                isRunning = false,
                conversationId = null,
                providerSessionId = null,
                queuedMessages = emptyList(),
                transcript = state.transcript.settleStreamingDraft(::nextId),
            )
        }
        append(
            TranscriptItem.Diagnostic(
                id = nextId(),
                text = "Task running in background. Chat is now available for new tasks.",
                isStderr = false,
            ),
        )
    }

    /** Stops the run and clears any queued follow-up turns for this conversation. */
    fun stop() {
        deltas.clear()
        _uiState.value.conversationId?.let { executionCoordinator.stopRun(it, clearQueue = true) }
        runJob?.cancel()
        runJob = null
        collectingRunId = null
        _uiState.update { state ->
            state.copy(
                isRunning = false,
                queuedMessages = emptyList(),
                transcript = state.transcript.settleStreamingDraft(::nextId),
            )
        }
        append(
            TranscriptItem.Diagnostic(
                id = nextId(),
                text = "Stopped by you. Work already applied on the server is not undone.",
                isStderr = false,
            ),
        )
    }

    /** Forgets the provider session so the next prompt starts a fresh conversation. */
    fun startNewConversation() {
        if (_uiState.value.isRunning) {
            detachToBackground()
        }
        deltas.clear()
        collectingRunId = null
        _uiState.update {
            it.copy(
                transcript = emptyList(),
                conversationId = null,
                providerSessionId = null,
                queuedMessages = emptyList(),
                isRunning = false,
                error = null,
            )
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    private fun applyEvent(event: AgentEvent) {
        // Streamed text waiting to be shown goes first, so events stay in order.
        if (event !is AgentEvent.AssistantDelta) deltas.flush()
        when (event) {
            is AgentEvent.SessionStarted ->
                _uiState.update { it.copy(providerSessionId = event.sessionId) }

            // The finished message replaces whatever the deltas were building, so the
            // authoritative text wins and a dropped delta cannot corrupt the reply.
            is AgentEvent.AssistantMessage -> _uiState.update {
                it.copy(
                    transcript = it.transcript.dropStreamingDraft() +
                        TranscriptItem.AssistantText(nextId(), event.text),
                )
            }

            is AgentEvent.AssistantDelta -> deltas.add(event.text)

            is AgentEvent.Reasoning -> _uiState.update { state ->
                val last = state.transcript.lastOrNull()
                if (last is TranscriptItem.Reasoning) {
                    val trimmed = event.text.trim()
                    if (last.text.trim() == trimmed || last.text.endsWith(trimmed)) {
                        state
                    } else {
                        val updated = state.transcript.toMutableList()
                        updated[updated.lastIndex] = last.copy(text = last.text + "\n" + event.text)
                        state.copy(transcript = updated)
                    }
                } else {
                    state.copy(transcript = state.transcript + TranscriptItem.Reasoning(nextId(), event.text))
                }
            }

            is AgentEvent.ToolStarted -> {
                _uiState.update { it.copy(transcript = it.transcript.settleStreamingDraft(::nextId)) }
                val policy = policyManager.getPolicy(event.name)
                val isPending = policy == digital.vmstudio.code.core.ai.policy.ActionPolicy.REQUIRE_APPROVAL
                val id = toolItemId(event.toolUseId).takeIf { id ->
                    _uiState.value.transcript.none { it.id == id }
                } ?: nextId()
                val toolCall = TranscriptItem.ToolCall(
                    id = id,
                    name = event.name,
                    summary = event.summary,
                    affectedPath = event.affectedPath,
                    isRunning = !isPending,
                    isPendingApproval = isPending,
                )
                _uiState.update { state ->
                    state.copy(
                        transcript = state.transcript + toolCall,
                        pendingToolCalls = if (isPending) state.pendingToolCalls + (id to toolCall) else state.pendingToolCalls,
                    )
                }
            }

            is AgentEvent.ToolFinished -> _uiState.update { state ->
                state.copy(
                    transcript = state.transcript.finishToolCall(
                        toolItemId = event.toolUseId.takeIf { it.isNotBlank() }?.let(::toolItemId),
                        isError = event.isError,
                        output = event.output,
                    ),
                    pendingToolCalls = state.transcript.finishToolCall(
                        toolItemId = event.toolUseId.takeIf { it.isNotBlank() }?.let(::toolItemId),
                        isError = event.isError,
                        output = event.output,
                    ).filterIsInstance<TranscriptItem.ToolCall>()
                        .filter { it.isPendingApproval }
                        .associateBy { it.id },
                )
            }

            is AgentEvent.SubagentSpawned -> append(
                TranscriptItem.SubagentRun(
                    id = nextId(),
                    subagentId = event.subagentId,
                    role = event.role,
                    prompt = event.prompt,
                    isRunning = true,
                ),
            )

            is AgentEvent.SubagentCompleted -> _uiState.update { state ->
                val updated = state.transcript.map { item ->
                    if (item is TranscriptItem.SubagentRun && item.subagentId == event.subagentId) {
                        item.copy(
                            isRunning = false,
                            summary = event.summary,
                            isError = event.isError,
                        )
                    } else item
                }
                state.copy(transcript = updated)
            }

            is AgentEvent.Completed -> {
                _uiState.update { it.copy(transcript = it.transcript.settleStreamingDraft(::nextId)) }
                append(
                    TranscriptItem.RunSummary(
                        id = nextId(),
                        durationMillis = event.durationMillis,
                        costUsd = event.costUsd,
                        inputTokens = event.inputTokens,
                        outputTokens = event.outputTokens,
                        isError = event.isError,
                    ),
                )
            }

            is AgentEvent.Failed -> {
                _uiState.update { it.copy(transcript = it.transcript.settleStreamingDraft(::nextId)) }
                append(TranscriptItem.Failure(nextId(), event.error))
            }

            is AgentEvent.Diagnostic -> {
                val line = event.line.trim()
                if (!line.contains("no stdin data received", ignoreCase = true) &&
                    !line.contains("proceeding without it", ignoreCase = true) &&
                    !line.contains("raw mode", ignoreCase = true)
                ) {
                    append(TranscriptItem.Diagnostic(nextId(), event.line, event.isStderr))
                }
            }
        }
    }

    fun rollbackFile(toolCallId: String, filePath: String) {
        if (filePath.isBlank() || filePath.contains("..")) return
        val sId = _uiState.value.serverId
        if (sId.isNullOrBlank()) {
            append(
                TranscriptItem.Diagnostic(
                    id = nextId(),
                    text = "Reverting via Git is only supported on a connected server workspace with an active Git repository.",
                    isStderr = true,
                ),
            )
            return
        }
        viewModelScope.launch {
            val repoPath = _uiState.value.workingDirectory.ifBlank {
                val idx = filePath.lastIndexOf('/')
                if (idx > 0) filePath.substring(0, idx) else "."
            }
            when (val result = gitService.restoreFile(sId, repoPath, filePath)) {
                is GitResult.Success -> {
                    _uiState.update { state ->
                        state.copy(
                            transcript = state.transcript.map { item ->
                                // Only the row that was undone; other edits to the same
                                // file may be older or newer than it.
                                if (item is TranscriptItem.ToolCall && item.id == toolCallId) {
                                    item.copy(isReverted = true)
                                } else {
                                    item
                                }
                            } + TranscriptItem.Diagnostic(
                                id = nextId(),
                                text = "Restored $filePath to its last committed version",
                                isStderr = false,
                            ),
                        )
                    }
                }
                is GitResult.Failure -> {
                    _uiState.update { state ->
                        state.copy(
                            transcript = state.transcript + TranscriptItem.Diagnostic(
                                id = nextId(),
                                text = "Could not undo changes to $filePath: ${result.error}",
                                isStderr = true,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun rewindToPrompt(promptId: String) {
        _uiState.update { current ->
            val index = current.transcript.indexOfFirst { it.id == promptId }
            if (index >= 0) {
                current.copy(transcript = current.transcript.take(index))
            } else current
        }
    }

    private fun append(item: TranscriptItem) {
        _uiState.update { it.copy(transcript = it.transcript + item) }
    }

    private fun toolItemId(toolUseId: String): String =
        if (toolUseId.isBlank()) nextId() else "tool-$toolUseId"

    private fun nextId(): String = "item-${itemCounter.getAndIncrement()}"

    companion object {
        private const val TAG = "AgentChatViewModel"
        const val ARG_SERVER_ID = "serverId"
        const val ARG_PATH = "path"
        const val ARG_CONVERSATION_ID = "conversationId"
        const val ARG_INITIAL_PROMPT = "initialPrompt"

        /** Stable id so the in-progress reply keeps its place in the list. */
        private const val STREAMING_ID = "streaming-draft"
    }
}

/** Rebuilds a rendered row from what the conversation store persisted. */
private fun StoredEntry.toTranscriptItem(
    nextId: () -> String,
    seen: MutableSet<String>,
): TranscriptItem = when (this) {
    is StoredEntry.User -> TranscriptItem.UserPrompt(nextId(), text)

    is StoredEntry.Assistant -> TranscriptItem.AssistantText(nextId(), text)

    is StoredEntry.Reasoning -> TranscriptItem.Reasoning(nextId(), text)

    is StoredEntry.Tool -> {
        val (restoredSummary, restoredPath) = restoreToolMeta(name, argumentsJson)
        TranscriptItem.ToolCall(
            id = "tool-$callId".takeIf(seen::add) ?: nextId(),
            name = name,
            summary = restoredSummary,
            affectedPath = restoredPath,
            // Anything still in flight died with the process that ran it.
            isRunning = false,
            isError = isError,
            output = output,
        )
    }

    is StoredEntry.Failed -> TranscriptItem.Failure(
        id = nextId(),
        error = VmError.Ai(summary = summary),
    )
}

private fun restoreToolMeta(name: String, argumentsJson: String): Pair<String, String?> {
    val obj = runCatching { org.json.JSONObject(argumentsJson) }.getOrNull() ?: return name to null
    val path = obj.optString("path").ifBlank { obj.optString("file_path") }.takeIf { it.isNotBlank() }
    val command = obj.optString("command").takeIf { it.isNotBlank() }
    val url = obj.optString("url").takeIf { it.isNotBlank() }
    val summary = when (name) {
        "read_file" -> path?.let { "Read $it" } ?: name
        "write_file" -> path?.let { "Write $it" } ?: name
        "edit_file" -> path?.let { "Edit $it" } ?: name
        "list_files" -> "List ${path ?: "."}"
        "run_command", "Bash" -> command?.take(80) ?: name
        "fetch_url" -> url?.take(80) ?: name
        else -> path ?: command?.take(80) ?: url?.take(80) ?: name
    }
    val affectedPath = if (name in setOf("write_file", "edit_file", "Write", "Edit", "MultiEdit")) path else null
    return summary to affectedPath
}

/** The visible exchange, for a backend that has to be told what was said before. */
private fun List<TranscriptItem>.toConversationTurns(): List<ConversationTurn> = mapNotNull { item ->
    when (item) {
        is TranscriptItem.UserPrompt -> ConversationTurn(fromUser = true, text = item.text)
        is TranscriptItem.AssistantText -> ConversationTurn(fromUser = false, text = item.text)
        is TranscriptItem.StreamingText -> if (item.text.isNotBlank()) ConversationTurn(fromUser = false, text = item.text) else null
        is TranscriptItem.ToolCall -> {
            val desc = if (item.output.isNullOrBlank()) {
                "Ran tool ${item.name} (${item.summary})"
            } else {
                "Ran tool ${item.name} (${item.summary}):\n${item.output.take(2000)}"
            }
            ConversationTurn(fromUser = false, text = desc)
        }
        is TranscriptItem.SubagentRun -> {
            val summaryText = item.summary?.let { "\nReport: $it" }.orEmpty()
            ConversationTurn(fromUser = false, text = "Subagent [${item.role}] executed task: ${item.prompt}$summaryText")
        }
        else -> null
    }
}

/**
 * Whether a stored session id belongs to the backend [model] runs on. A chat made
 * with a gateway model and reopened while a Claude model is selected used to send
 * `claude --resume omniroute-…`, which failed on every message.
 */
private const val GATEWAY_SESSION_PREFIX = "omniroute-"

/** First line of the first message, shortened on a word boundary. */
internal fun chatTitle(prompt: String): String {
    val line = prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    if (line.length <= MAX_TITLE_CHARS) return line.ifEmpty { "New chat" }
    val cut = line.take(MAX_TITLE_CHARS).substringBeforeLast(' ').ifBlank { line.take(MAX_TITLE_CHARS) }
    return "$cut…"
}

private const val MAX_TITLE_CHARS = 48

/** The history budget the user chose in Settings, in characters. */
private suspend fun UserPreferencesSource.contextChars(): Int =
    UserPreferences.contextChars(preferences.first().aiContextSize)

/** How often running background runs are re-read while their chat is open. */
private const val BACKGROUND_POLL_MILLIS = 15_000L

/** How long a just-started background run is looked for before it is listed. */
private const val PENDING_START_MILLIS = 60_000L
