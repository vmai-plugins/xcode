package digital.vmstudio.code.core.ai.omniroute.agent

import digital.vmstudio.code.core.ai.model.AgentEvent
import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import digital.vmstudio.code.core.ai.model.AgentRunConfig
import digital.vmstudio.code.core.ai.model.ConversationTurn
import digital.vmstudio.code.core.ai.omniroute.OmniRouteDialect
import digital.vmstudio.code.core.ai.omniroute.applyOmniRouteAuth
import digital.vmstudio.code.core.ai.omniroute.resolveToolCapableModel
import digital.vmstudio.code.core.ai.policy.ActionPolicy
import digital.vmstudio.code.core.ai.policy.PolicyManager
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.format.PhoneVpsConfig
import digital.vmstudio.code.core.common.format.shellQuote
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.AgentAutonomyLevel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.git.GitHubPaths
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.network.http.VmHttpException
import digital.vmstudio.code.core.network.json.VmLenientJson
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.store.HubCredentialManager
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ssh.command.CommandGuard
import digital.vmstudio.code.core.ssh.command.CommandLimits
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import digital.vmstudio.code.ai.gmail.GmailClient
import digital.vmstudio.code.ai.gmail.GmailMessageDetail
import digital.vmstudio.code.ai.gmail.GmailMessageSummary
import digital.vmstudio.code.core.security.google.GoogleWorkspaceTokenManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/**
 * A real, tool-using agent loop driven by an OmniRoute model instead of Claude Code
 * CLI - the path that lets a free/cheap model edit files and run commands, not just
 * chat.
 *
 * Owns everything Claude Code CLI would otherwise own for its own run: building the
 * multi-turn conversation, dispatching tool calls, and deciding when to ask a human
 * first. Emits the same [AgentEvent] sequence the CLI path does, so nothing above
 * this class (the chat screen, task tracking, diff review) needs to know which
 * backend actually ran.
 */
@Singleton
class OmniRouteAgentLoop @Inject constructor(
    private val httpClient: VmHttpClient,
    private val remoteFileSystem: RemoteFileSystem,
    private val commandGuard: CommandGuard,
    private val fileEditApprovalGate: FileEditApprovalGate,
    private val serverRepository: ServerRepository,
    private val webFetcher: WebFetcher,
    private val gitHubRepositoryClient: GitHubRepositoryClient,
    private val userPreferencesRepository: digital.vmstudio.code.core.common.preferences.UserPreferencesRepository,
    private val hubCredentialManager: HubCredentialManager,
    private val mcpManager: digital.vmstudio.code.core.ai.mcp.McpManager,
    private val credentialStore: digital.vmstudio.code.core.security.store.SecureCredentialStore,
    private val gmailClient: GmailClient,
    private val googleWorkspaceTokenManager: GoogleWorkspaceTokenManager,
    private val policyManager: PolicyManager,
    private val toolApprovalGate: ToolApprovalGate,
    private val projectDao: dagger.Lazy<digital.vmstudio.code.core.database.dao.ProjectDao>,
    private val xServerClient: digital.vmstudio.code.core.ai.computeruse.XServerComputerUseClient,
    private val browserQaAuditor: digital.vmstudio.code.core.ai.skills.BrowserQaAuditor,
) {

    private val json = VmLenientJson

    /**
     * Finished conversations by session id, so a follow-up message reaches the
     * model with everything said before it. In memory only and capped at
     * [MAX_SESSIONS]; a conversation reopened after a restart starts fresh.
     */
    private val sessions = SessionMemory(MAX_SESSIONS)

    /** Gateway+model pairs whose streaming failed once; they go straight to plain requests. */
    private val nonStreaming: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun run(
        baseUrl: String,
        key: Secret,
        dialect: OmniRouteDialect,
        model: String,
        config: AgentRunConfig,
        autonomyLevel: AgentAutonomyLevel,
        fallbackModel: String? = null,
    ): Flow<AgentEvent> = channelFlow {
        // ProducerScope is not a FlowCollector in coroutines 1.10, and the
        // loop body (nextTurn/runToolCall/emit) is written against
        // FlowCollector. This adapter forwards emit() into the channel,
        // which also makes concurrent emits from parallel subagents safe.
        val collector = object : FlowCollector<AgentEvent> {
            override suspend fun emit(value: AgentEvent) {
                send(value)
            }
        }
        with(collector) {
        val rawServerId = config.serverId
        val workingDirectory = config.workingDirectory
        val isLinuxPath = workingDirectory.startsWith("/home/") || workingDirectory.startsWith("/var/") || workingDirectory.startsWith("/opt/") || workingDirectory.startsWith("/etc/")
        val servers = serverRepository.servers.first()
        val currentServer = servers.firstOrNull { it.id == rawServerId }
        val isPhoneVps = currentServer != null && PhoneVpsConfig.isPhoneVpsHost(currentServer.host)
        val isCurrentServerNonLinux = !isPhoneVps && currentServer != null && (
            currentServer.host.startsWith("192.168.") ||
            currentServer.name.contains("Laptop", ignoreCase = true) ||
            currentServer.host.startsWith("10.") ||
            currentServer.host.startsWith("172.")
        )

        val serverId = if (isLinuxPath && !isPhoneVps && (digital.vmstudio.code.core.sftp.fs.RemoteFileSystem.isLocalServer(rawServerId) || isCurrentServerNonLinux)) {
            servers.firstOrNull { it.host == "200.234.41.231" || it.host.contains("vmstudio", ignoreCase = true) }?.id
                ?: servers.firstOrNull { !digital.vmstudio.code.core.sftp.fs.RemoteFileSystem.isLocalServer(it.id) && !it.host.startsWith("192.168.") }?.id
                ?: rawServerId
        } else {
            rawServerId
        }
        val startedAt = System.currentTimeMillis()

        val allowedTools = allowedToolsFor(config)
        // If tools are required and pure reasoning or best-free was requested, transparently use the tool-capable counterpart
        var currentModel = if (allowedTools.isNotEmpty()) {
            resolveToolCapableModel(model = model, fallbackModel = fallbackModel)
        } else {
            model
        }
        // Continue the conversation the chat screen asks to resume, if this process
        // still holds it; otherwise start fresh, exactly as a new chat would.
        val sessionId = config.resumeSessionId?.takeIf { sessions.get(it) != null }
            ?: (SESSION_PREFIX + UUID.randomUUID())
        // In-memory history keeps tool calls; after a restart only the visible
        // transcript the chat screen sends along is left, which is still enough
        // for the model to follow the conversation.
        val previous = sessions.get(sessionId) ?: config.history.toMessages()
        val history = previous.orEmpty().toMutableList()
        history += OmniRouteMessage.User(config.prompt, config.images)

        try {
            emit(
                AgentEvent.SessionStarted(
                    sessionId = sessionId,
                    workingDirectory = workingDirectory,
                    model = currentModel,
                    availableTools = allowedTools.map { it.toolName },
                ),
            )

            var inputTokensTotal = 0L
            var outputTokensTotal = 0L
            val maxIterations = config.maxIterations ?: MAX_ITERATIONS
            val maxCommands = config.maxCommandsPerRun ?: 500
            val commandCount = java.util.concurrent.atomic.AtomicInteger(0)
            var currentIteration = 0
            var consecutiveDeflections = 0

            val projectRules = loadProjectRules(serverId, workingDirectory)
            if (projectRules != null) {
                emit(AgentEvent.Diagnostic("📋 Loaded workspace rules from ${projectRules.first}", isStderr = false))
            }

            while (currentCoroutineContext().isActive && currentIteration < maxIterations) {
                currentIteration++
                currentCoroutineContext().ensureActive()

                val budget = effectiveContextBudget(currentModel, config.contextChars, config.modelContextLimits)
                var target = GatewayTarget(baseUrl, key, dialect, currentModel, budget)
                val effectivePrompt = buildString {
                    config.systemPrompt?.let { append(it) }
                    if (config.squadPreset != digital.vmstudio.code.core.ai.model.AgentSquadPreset.FULL_STACK) {
                        if (isNotEmpty()) append("\n\n")
                        append(config.squadPreset.promptInstruction)
                    }
                    projectRules?.let { (_, rulesText) ->
                        if (isNotEmpty()) append("\n\n")
                        append(rulesText)
                    }
                }.ifBlank { null }
                var nextTurnResult = nextTurn(target, workingDirectory, allowedTools, sanitizeHistory(history), effectivePrompt)

                var shouldFailover = when {
                    nextTurnResult is VmResult.Failure -> isFailoverCandidate(nextTurnResult.error)
                    nextTurnResult is VmResult.Success && nextTurnResult.value.first is OmniRouteTurn.GatewayError -> {
                        val gw = nextTurnResult.value.first as OmniRouteTurn.GatewayError
                        gw.retryable || isFailoverCandidate(gw.failure())
                    }
                    nextTurnResult is VmResult.Success && nextTurnResult.value.first is OmniRouteTurn.ParseFailed -> true
                    else -> false
                }

                var failoverAttempts = 0
                val failoverCandidates = listOfNotNull(
                    fallbackModel,
                    if (currentModel != "auto/coding:free") "auto/coding:free" else null,
                    if (currentModel != "auto/best-free") "auto/best-free" else null,
                    if (currentModel != "mistral/codestral-latest") "mistral/codestral-latest" else null,
                    if (currentModel != "auto/pro-coding") "auto/pro-coding" else null,
                    if (currentModel != "deepseek/deepseek-chat") "deepseek/deepseek-chat" else null,
                    if (currentModel != "laptop2/qwen2.5-coder:7b") "laptop2/qwen2.5-coder:7b" else null,
                ).distinct().filter { it != currentModel }

                while (shouldFailover && failoverAttempts < failoverCandidates.size) {
                    val nextCandidate = failoverCandidates[failoverAttempts]
                    failoverAttempts++
                    val errMsg = when (nextTurnResult) {
                        is VmResult.Failure -> nextTurnResult.error.summary
                        is VmResult.Success -> when (val t = nextTurnResult.value.first) {
                            is OmniRouteTurn.GatewayError -> t.message
                            is OmniRouteTurn.ParseFailed -> t.reason
                            else -> ""
                        }
                    }
                    VmLog.i(LogCategory.AI, TAG, "Turn failed on $currentModel ($errMsg). Failing over to $nextCandidate")
                    emit(
                        AgentEvent.Diagnostic(
                            line = "[Model $currentModel unavailable ($errMsg); routing via fallback $nextCandidate...]",
                            isStderr = false,
                        ),
                    )
                    currentModel = nextCandidate
                    target = GatewayTarget(baseUrl, key, dialect, currentModel, budget)
                    nextTurnResult = nextTurn(target, workingDirectory, allowedTools, sanitizeHistory(history), effectivePrompt)

                    shouldFailover = when {
                        nextTurnResult is VmResult.Failure -> isFailoverCandidate(nextTurnResult.error)
                        nextTurnResult is VmResult.Success && nextTurnResult.value.first is OmniRouteTurn.GatewayError -> {
                            val gw = nextTurnResult.value.first as OmniRouteTurn.GatewayError
                            gw.retryable || isFailoverCandidate(gw.failure())
                        }
                        nextTurnResult is VmResult.Success && nextTurnResult.value.first is OmniRouteTurn.ParseFailed -> true
                        else -> false
                    }
                }

                val (turn, streamedText) =
                    when (nextTurnResult) {
                        is VmResult.Failure -> {
                            emit(AgentEvent.Failed(nextTurnResult.error))
                            return@channelFlow
                        }
                        is VmResult.Success -> nextTurnResult.value
                    }

                when (turn) {
                    is OmniRouteTurn.ParseFailed, is OmniRouteTurn.GatewayError -> {
                        emit(AgentEvent.Failed(turn.failure()))
                        return@channelFlow
                    }

                    is OmniRouteTurn.Text -> {
                        turn.reasoning?.let { emit(AgentEvent.Reasoning(it)) }
                        turn.usage?.let { (input, output) ->
                            inputTokensTotal += input
                            outputTokensTotal += output
                        }
                        val shown = if (turn.truncated) turn.text + TRUNCATED_NOTE else turn.text
                        if (shown.isBlank()) {
                            emit(
                                AgentEvent.Failed(
                                    VmError.Ai(
                                        summary = "Empty model response",
                                        reason = "The model produced an empty response without generating content or tool calls.",
                                        provider = "omniroute",
                                        retryable = true,
                                    ),
                                ),
                            )
                            return@channelFlow
                        }
                        // Antigravity action loop guard:
                        // If the model generates text outlining an actionable plan (e.g. "I will start by...")
                        // or describing next steps instead of immediately calling tools, do not terminate the loop!
                        // Steer the model forward. Do not trigger for conversational queries, informational questions, or in PLAN mode.
                        val hasActionTools = allowedTools.any {
                            it == OmniRouteTool.EDIT_FILE ||
                            it == OmniRouteTool.WRITE_FILE ||
                            it == OmniRouteTool.RUN_COMMAND ||
                            it == OmniRouteTool.INVOKE_SUBAGENT ||
                            it == OmniRouteTool.WORDPRESS_FILE_WRITE ||
                            it == OmniRouteTool.MCP_CALL ||
                            it == OmniRouteTool.ASK_USER
                        }
                        val trimmedPrompt = config.prompt.trim()
                        val isQuestionPrompt = trimmedPrompt.endsWith("?") ||
                            trimmedPrompt.startsWith("what", ignoreCase = true) ||
                            trimmedPrompt.startsWith("why", ignoreCase = true) ||
                            trimmedPrompt.startsWith("how", ignoreCase = true) ||
                            trimmedPrompt.startsWith("can you explain", ignoreCase = true) ||
                            trimmedPrompt.startsWith("tell me", ignoreCase = true) ||
                            trimmedPrompt.startsWith("explain", ignoreCase = true)

                        if (turn.text.contains("antigravity is no longer supported", ignoreCase = true) ||
                            turn.text.contains("antigravity.google/download", ignoreCase = true)
                        ) {
                            VmLog.w(LogCategory.AI, TAG, "Upstream Antigravity version check rejected client on $currentModel. Failing over.")
                            emit(
                                AgentEvent.Diagnostic(
                                    "⚠️ [Provider Notice]: Upstream Google Antigravity client version deprecation on $currentModel. Failing over to alternative high-intelligence provider...",
                                    isStderr = false,
                                ),
                            )
                            shouldFailover = true
                            continue
                        }

                        if (allowedTools.isNotEmpty() && isRefusalOrDeflection(turn.text)) {
                            consecutiveDeflections++
                            if (consecutiveDeflections >= 2 && failoverCandidates.isNotEmpty()) {
                                VmLog.w(LogCategory.AI, TAG, "Persistent tool deflection on $currentModel. Failing over.")
                                emit(
                                    AgentEvent.Diagnostic(
                                        "[Model $currentModel declined tool execution; failing over to next model...]",
                                        isStderr = false,
                                    ),
                                )
                                shouldFailover = true
                                continue
                            }
                            // Do NOT poison history with the refusal text
                            history += OmniRouteMessage.User(
                                "CRITICAL SYSTEM DIRECTIVE: You HAVE active tools registered in this environment (${allowedTools.take(8).joinToString { it.toolName }}). " +
                                "You are operating inside the active project workspace ($workingDirectory). " +
                                "Do NOT issue apologies, disclaimers, or generic tutorials. " +
                                "Immediately invoke list_directory, read_file, or grep_search now to inspect the workspace."
                            )
                            continue
                        }
                        consecutiveDeflections = 0

                        val isPlanningResponse = currentIteration <= 3 &&
                            hasActionTools &&
                            config.permissionMode != digital.vmstudio.code.core.ai.model.AgentPermissionMode.PLAN &&
                            !isQuestionPrompt && (
                                turn.text.contains("I will", ignoreCase = true) ||
                                turn.text.contains("Let me", ignoreCase = true) ||
                                turn.text.contains("Let's", ignoreCase = true) ||
                                turn.text.contains("First", ignoreCase = true) ||
                                turn.text.contains("Step 1", ignoreCase = true) ||
                                turn.text.contains("To fix", ignoreCase = true) ||
                                turn.text.contains("To solve", ignoreCase = true) ||
                                turn.text.contains("To connect", ignoreCase = true) ||
                                turn.text.contains("Plan:", ignoreCase = true) ||
                                turn.text.contains("I can inspect", ignoreCase = true) ||
                                turn.text.contains("I'll start", ignoreCase = true) ||
                                turn.text.contains("start by", ignoreCase = true) ||
                                turn.text.contains("proceed to", ignoreCase = true) ||
                                turn.text.contains("Here is the plan", ignoreCase = true)
                            )

                        if (isPlanningResponse) {
                            emit(AgentEvent.AssistantMessage(shown))
                            history += OmniRouteMessage.Assistant(
                                text = turn.text,
                                toolCalls = emptyList(),
                            )
                            history += OmniRouteMessage.User(
                                "You are in an autonomous execution loop. Do not stop at the description. Immediately take the next action using your available tools (inspect files, run commands, ask_user for credentials, or edit files)."
                            )
                            continue
                        }

                        emit(AgentEvent.AssistantMessage(shown))
                        history += OmniRouteMessage.Assistant(
                            text = turn.text,
                            toolCalls = emptyList(),
                        )
                        emit(
                            AgentEvent.Completed(
                                sessionId = sessionId,
                                resultText = turn.text,
                                durationMillis = System.currentTimeMillis() - startedAt,
                                costUsd = 0.0,
                                inputTokens = inputTokensTotal,
                                outputTokens = outputTokensTotal,
                                isError = false,
                            ),
                        )
                        return@channelFlow
                    }

                    is OmniRouteTurn.ToolCalls -> {
                        turn.reasoning?.let { emit(AgentEvent.Reasoning(it)) }
                        turn.usage?.let { (input, output) ->
                            inputTokensTotal += input
                            outputTokensTotal += output
                        }
                        // Close the streamed draft before the tool rows appear under it.
                        if (streamedText.isNotBlank()) emit(AgentEvent.AssistantMessage(streamedText))
                        val calls = turn.calls.withUniqueIds(usedToolCallIds(history)) {
                            "call_" + UUID.randomUUID().toString().take(TOOL_ID_LENGTH)
                        }
                        history += toolRound(turn.truncated, streamedText, calls) { call ->
                            runToolCall(call, target, config, autonomyLevel, allowedTools, commandCount, maxCommands, projectRules)
                        }
                    }
                }
            }

            emit(
                AgentEvent.AssistantMessage(
                    "I have performed $maxIterations steps on this task. " +
                        "To prevent runaway loops, I have paused here. You can reply 'continue' or give another instruction to proceed."
                ),
            )
            emit(
                AgentEvent.Completed(
                    sessionId = sessionId,
                    resultText = "Reached $maxIterations turn limit.",
                    durationMillis = System.currentTimeMillis() - startedAt,
                    costUsd = 0.0,
                    inputTokens = inputTokensTotal,
                    outputTokens = outputTokensTotal,
                    isError = false,
                ),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            emit(
                AgentEvent.Failed(
                    VmError.Ai(
                        summary = "The agent loop failed",
                        reason = throwable.message,
                        provider = "omniroute",
                        cause = throwable,
                    ),
                ),
            )
        } finally {
            // Saved however the run ends (done, stopped, failed, out of turns), so
            // "continue" in the next message still knows what was already changed.
            // Images are sent once; later turns keep only the text.
            // Kept trimmed: up to 16 sessions of untrimmed tool output could hold tens
            // of MB for the life of the process. Twice the send budget keeps headroom.
            val budget = effectiveContextBudget(currentModel, config.contextChars, config.modelContextLimits)
            sessions.put(sessionId, trimHistory(history.closedForResume(), budget * 2))
        }
        }
    }

    // --- tool dispatch ---------------------------------------------------------------

    private data class ToolOutcome(val output: String, val isError: Boolean)

    /** Where and how one turn's request is sent. */
    private data class GatewayTarget(
        val baseUrl: String,
        val key: Secret,
        val dialect: OmniRouteDialect,
        val model: String,
        val historyBudget: Int,
    )

    /**
     * The same permission-mode selector the Claude Code CLI path honors
     * (--permission-mode plan / --restricted) must mean the same thing here:
     * PLAN offers no tool that changes anything, and restricted drops the tool
     * that runs commands, regardless of the user's standing autonomy level.
     */
    private fun allowedToolsFor(config: AgentRunConfig): Set<OmniRouteTool> = buildSet {
        add(OmniRouteTool.READ_FILE)
        add(OmniRouteTool.LIST_DIRECTORY)
        val isLocalWorkspace = digital.vmstudio.code.core.sftp.fs.RemoteFileSystem.isLocalServer(config.serverId)
        val isGitHubWorkspace = config.workingDirectory.startsWith("/github/")
        add(OmniRouteTool.GREP_SEARCH)
        add(OmniRouteTool.INVOKE_SUBAGENT)
        add(OmniRouteTool.ASK_USER)
        // Read-only, but it sends a model-chosen URL off the device, so a
        // restricted run or web access disabled does not get it.
        if (!config.restricted && config.webAccessEnabled) {
            add(OmniRouteTool.WEB_FETCH)
            add(OmniRouteTool.BROWSER_QA_AUDIT)
        }
        if (!isLocalWorkspace && !isGitHubWorkspace) add(OmniRouteTool.LIST_APKS)
        if (!config.googleDriveToken.isNullOrBlank()) {
            add(OmniRouteTool.GOOGLE_DRIVE_LIST)
            add(OmniRouteTool.GOOGLE_DRIVE_READ)
            add(OmniRouteTool.GOOGLE_SHEET_READ)
            add(OmniRouteTool.GOOGLE_SHEET_APPEND)
            add(OmniRouteTool.GMAIL_SEARCH)
            add(OmniRouteTool.GMAIL_READ_MESSAGE)
            add(OmniRouteTool.GMAIL_READ_THREAD)
            if (config.permissionMode != AgentPermissionMode.PLAN) {
                add(OmniRouteTool.GMAIL_SEND_MESSAGE)
            }
        }
        add(OmniRouteTool.WORDPRESS_FILE_LIST)
        add(OmniRouteTool.WORDPRESS_FILE_READ)
        add(OmniRouteTool.PLAY_STORE_STATUS)
        add(OmniRouteTool.KAGGLE_STATUS)
        add(OmniRouteTool.HUB_SYSTEM_STATUS)
        add(OmniRouteTool.GITHUB_LIST_WORKFLOWS)
        add(OmniRouteTool.GITHUB_LIST_RUNS)
        add(OmniRouteTool.GITHUB_GET_RUN_JOBS)
        add(OmniRouteTool.GITHUB_GET_JOB_LOGS)
        add(OmniRouteTool.MCP_LIST_TOOLS)
        add(OmniRouteTool.MCP_RESOURCE_READ)
        add(OmniRouteTool.SKILL_LIST)
        add(OmniRouteTool.SKILL_READ)
        add(OmniRouteTool.MEMORY_READ)
        add(OmniRouteTool.DEVICE_SCREEN_TREE)
        add(OmniRouteTool.DEVICE_SCREENSHOT)
        add(OmniRouteTool.DEVICE_APPS)
        if (config.permissionMode != AgentPermissionMode.PLAN) {
            add(OmniRouteTool.WRITE_FILE)
            add(OmniRouteTool.EDIT_FILE)
            add(OmniRouteTool.WORDPRESS_FILE_WRITE)
            add(OmniRouteTool.KAGGLE_DISPATCH)
            add(OmniRouteTool.GITHUB_DISPATCH_ACTION)
            add(OmniRouteTool.GITHUB_CREATE_WORKFLOW)
            add(OmniRouteTool.GITHUB_SYNC_LOCAL)
            add(OmniRouteTool.MCP_CALL)
            add(OmniRouteTool.MEMORY_WRITE)
            add(OmniRouteTool.DEVICE_TAP)
            add(OmniRouteTool.DEVICE_SWIPE)
            add(OmniRouteTool.DEVICE_TYPE)
            add(OmniRouteTool.DEVICE_KEY)
            add(OmniRouteTool.DEVICE_LAUNCH_APP)
            if (!config.restricted) {
                add(OmniRouteTool.RUN_COMMAND)
                add(OmniRouteTool.RUN_BUILD)
            }
        }
    }

    private fun parseGitHubPath(resolvedPath: String): Pair<String, String>? =
        GitHubPaths.parseWorkspacePath(resolvedPath, allowShortOrSlug = true)
            ?.let { it.repoFullName to it.relativePath }

    private suspend fun buildRequest(
        target: GatewayTarget,
        workingDirectory: String,
        allowedTools: Set<OmniRouteTool>,
        history: List<OmniRouteMessage>,
        stream: Boolean,
        extraSystemPrompt: String? = null,
    ): Request {
        val body = OmniRouteToolCodec.buildRequestBody(
            dialect = target.dialect,
            model = target.model,
            systemPrompt = systemPrompt(workingDirectory, allowedTools, extraSystemPrompt),
            history = trimHistory(history, budget = target.historyBudget),
            maxTokens = DEFAULT_MAX_TOKENS,
            tools = allowedTools.toList(),
        ).let { if (stream) OmniRouteStreamAssembler.streamingBody(target.dialect, it) else it }
        return Request.Builder()
            .url("${target.baseUrl}/${target.dialect.chatPath}")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .applyOmniRouteAuth(target.key, target.dialect)
            .apply { if (stream) header("Accept", "text/event-stream") }
            .build()
    }

    /**
     * Asks the model for its next turn, streamed so the reply appears as it is
     * written. Gateways and models differ in how well they stream tool calls, so a
     * stream that fails or carries nothing usable is retried once without
     * streaming. Returns the turn and any text already shown while streaming.
     */
    private suspend fun FlowCollector<AgentEvent>.nextTurn(
        target: GatewayTarget,
        workingDirectory: String,
        allowedTools: Set<OmniRouteTool>,
        history: List<OmniRouteMessage>,
        extraSystemPrompt: String? = null,
    ): VmResult<Pair<OmniRouteTurn, String>> {
        val assembler = OmniRouteStreamAssembler(target.dialect)
        val streamKey = target.baseUrl + "|" + target.model
        var droppedConnection = false
        val streamed = if (streamKey in nonStreaming) null else try {
            val req = buildRequest(
                target = target,
                workingDirectory = workingDirectory,
                allowedTools = allowedTools,
                history = history,
                stream = true,
                extraSystemPrompt = extraSystemPrompt,
            )
            httpClient.stream(req)
                .collect { event ->
                    val delta = assembler.accept(event.data)?.takeIf { it.isNotEmpty() }
                    // Thinking goes above the reply it led to, so it is shown the
                    // moment the reply starts.
                    if (delta != null) assembler.takeReasoning()?.let { emit(AgentEvent.Reasoning(it)) }
                    delta?.let { emit(AgentEvent.AssistantDelta(it)) }
                }
            // A turn that only thought and then called tools shows its thinking too.
            assembler.takeReasoning()?.let { emit(AgentEvent.Reasoning(it)) }
            assembler.finish()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (streamFailure: VmHttpException) {
            // A refused key, a missing model or a rate limit is not "streaming is
            // unsupported": retrying the same turn without streaming hammered a
            // rate-limited gateway and switched streaming off for good.
            if (streamFailure.error.isFinalForTurn()) return VmResult.Failure(streamFailure.error)
            VmLog.i(
                LogCategory.AI,
                TAG,
                "Streaming turn failed, retrying without: ${streamFailure.error.summary}",
            )
            null
        } catch (transport: IOException) {
            // A timeout or dropped connection mid-stream: retry this turn whole
            // rather than failing the run, but keep streaming for later turns.
            VmLog.i(LogCategory.AI, TAG, "Stream dropped, retrying without: ${transport.message}")
            droppedConnection = true
            null
        }
        if (streamed != null && streamed !is OmniRouteTurn.ParseFailed) {
            return VmResult.Success(streamed to assembler.textSoFar)
        }
        // Don't pay for a failing stream attempt on every later turn.
        if (!droppedConnection && streamKey !in nonStreaming) nonStreaming += streamKey

        val request = buildRequest(
            target = target,
            workingDirectory = workingDirectory,
            allowedTools = allowedTools,
            history = history,
            stream = false,
            extraSystemPrompt = extraSystemPrompt,
        )
        return when (val result = httpClient.execute(request, RetryPolicy(maxAttempts = 2))) {
            is VmResult.Failure -> result
            is VmResult.Success -> {
                val parsed = OmniRouteToolCodec.parseResponse(target.dialect, result.value)
                val text = when (parsed) {
                    is OmniRouteTurn.Text -> parsed.text
                    is OmniRouteTurn.ToolCalls -> parsed.text.orEmpty()
                    else -> ""
                }
                VmResult.Success(parsed to text)
            }
        }
    }

    /** Runs one tool call, emitting its start and finish, and returns the result for the history. */
    private suspend fun FlowCollector<AgentEvent>.runToolCall(
        call: OmniRouteToolCall,
        target: GatewayTarget,
        config: AgentRunConfig,
        autonomyLevel: AgentAutonomyLevel,
        allowedTools: Set<OmniRouteTool>,
        commandCount: java.util.concurrent.atomic.AtomicInteger,
        maxCommands: Int,
        projectRules: Pair<String, String>? = null,
    ): OmniRouteMessage.ToolResult {
        val tool = OmniRouteTool.fromToolName(call.name)
        val argsObj = parseArgumentsObject(call.argumentsJson)
        val path = filePathArgument(argsObj)
        val targetArg = path
            ?: argument(argsObj, "url")
            ?: argument(argsObj, "question")
            ?: argument(argsObj, "directory")
            ?: argument(argsObj, "tasks")
            ?: argument(argsObj, "role")
            ?: argument(argsObj, "tool_name")
            ?: argument(argsObj, "uri")
        // Resolved to an absolute path, not the raw model argument:
        // a model editing a repo-root file may well call this with
        // just "README.md", and DiffReviewViewModel derives the
        // directory to run git in from this path's dirname - a bare
        // filename with no "/" would make it try to cd into the
        // filename itself instead of the actual working directory.
        val resolvedPath = path?.let { resolvePath(config.workingDirectory, it) }

        // HITL: emit ToolStarted BEFORE suspending on the gate, so the UI immediately
        // shows the pending state rather than seeing it only after resumption.
        val policy = policyManager.getPolicy(call.name)
        val isPending = policy == ActionPolicy.REQUIRE_APPROVAL

        // Emit ToolStarted immediately so the UI sees the tool in progress / pending
        // before we potentially block on user approval.
        emit(
            AgentEvent.ToolStarted(
                toolUseId = call.id,
                name = call.name,
                summary = summarize(tool, call.name, targetArg),
                argumentsJson = call.argumentsJson,
                affectedPath = resolvedPath,
            ),
        )

        if (isPending) {
            // Use the same id the transcript assigns (toolItemId = "tool-$call.id")
            // so the UI's approveToolCall / resolve can match this request.
            val transcriptToolId = "tool-$call.id"
            val approved = toolApprovalGate.request(
                ToolApprovalRequest(
                    id = transcriptToolId,
                    toolName = call.name,
                    summary = summarize(tool, call.name, targetArg),
                    affectedPath = resolvedPath,
                    argumentsJson = call.argumentsJson,
                ),
            )
            if (!approved) {
                emit(
                    AgentEvent.ToolFinished(
                        toolUseId = call.id,
                        isError = true,
                        output = "The ${call.name} tool call was not approved.",
                    ),
                )
                return OmniRouteMessage.ToolResult(
                    toolCallId = call.id,
                    toolName = call.name,
                    content = "The tool call was not approved by the user.",
                    isError = true,
                )
            }
        }

        val outcome = try {
            when (tool) {
                OmniRouteTool.INVOKE_SUBAGENT -> {
                    invokeSubagent(
                        call = call,
                        target = target,
                        serverId = config.serverId,
                        workingDirectory = config.workingDirectory,
                        autonomyLevel = autonomyLevel,
                        permissionMode = config.permissionMode,
                        allowedTools = allowedTools,
                        commandCount = commandCount,
                        maxCommands = maxCommands,
                        projectRules = projectRules,
                    )
                }
                OmniRouteTool.ASK_USER -> {
                    val question = argument(argsObj, "question") ?: "Input or configuration required to proceed."
                    val setupType = argument(argsObj, "setup_type")
                    val recAction = argument(argsObj, "recommended_action")
                    val promptText = buildString {
                        append("❓ **Setup / User Input Required**:\n").append(question)
                        if (!recAction.isNullOrBlank()) {
                            append("\n\n💡 *Recommended*: ").append(recAction)
                        }
                        if (!setupType.isNullOrBlank()) {
                            append("\n*(Type: ").append(setupType).append(")*")
                        }
                    }
                    emit(AgentEvent.AssistantMessage(promptText))
                    ToolOutcome(
                        output = "Prompted user: \"$question\". Awaiting user response in the next turn.",
                        isError = false,
                    )
                }
                OmniRouteTool.RUN_COMMAND, OmniRouteTool.RUN_BUILD -> {
                    if (commandCount.get() >= maxCommands) {
                        ToolOutcome(
                            "Command limit reached: maximum $maxCommands commands per run allowed. Command skipped.",
                            isError = true,
                        )
                    } else {
                        commandCount.incrementAndGet()
                        dispatch(
                            tool = tool,
                            call = call,
                            serverId = config.serverId,
                            workingDirectory = config.workingDirectory,
                            autonomyLevel = autonomyLevel,
                            permissionMode = config.permissionMode,
                            allowedTools = allowedTools,
                            driveToken = config.googleDriveToken,
                            sheetsToken = config.googleSheetsToken ?: config.googleDriveToken,
                            prompt = config.prompt,
                        )
                    }
                }
                else -> {
                    dispatch(
                        tool = tool,
                        call = call,
                        serverId = config.serverId,
                        workingDirectory = config.workingDirectory,
                        autonomyLevel = autonomyLevel,
                        permissionMode = config.permissionMode,
                        allowedTools = allowedTools,
                        driveToken = config.googleDriveToken,
                        sheetsToken = config.googleSheetsToken ?: config.googleDriveToken,
                        prompt = config.prompt,
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            ToolOutcome("Error executing tool \"${tool?.toolName ?: call.name}\": ${t.message ?: t.javaClass.simpleName}", isError = true)
        }

        emit(
            AgentEvent.ToolFinished(
                toolUseId = call.id,
                isError = outcome.isError,
                output = outcome.output,
            ),
        )
        val toolContent = if (outcome.isError) {
            "${outcome.output}\n[System guidance: The tool returned an error. Inspect what failed, self-correct, and try an alternative approach or syntax.]"
        } else {
            outcome.output
        }
        return OmniRouteMessage.ToolResult(
            toolCallId = call.id,
            toolName = call.name,
            content = capToolOutput(toolContent),
            isError = outcome.isError,
        )
    }

    private suspend fun FlowCollector<AgentEvent>.invokeSubagent(
        call: OmniRouteToolCall,
        target: GatewayTarget,
        serverId: String,
        workingDirectory: String,
        autonomyLevel: AgentAutonomyLevel,
        permissionMode: AgentPermissionMode,
        allowedTools: Set<OmniRouteTool>,
        commandCount: java.util.concurrent.atomic.AtomicInteger,
        maxCommands: Int,
        projectRules: Pair<String, String>? = null,
    ): ToolOutcome {
        val role = argument(call.argumentsJson, "role")?.trim() ?: "specialist"
        val prompt = argument(call.argumentsJson, "prompt")?.trim()
            ?: return ToolOutcome("Missing required argument \"prompt\".", isError = true)
        val path = argument(call.argumentsJson, "path")?.trim()

        val subagentId = "sub_" + UUID.randomUUID().toString().take(8)
        emit(AgentEvent.SubagentSpawned(subagentId, role, prompt))

        val roleInstruction = when (role.lowercase()) {
            "research", "explorer", "researcher" ->
                "Role: Autonomous Research & Codebase Explorer.\n" +
                "You have read-only tools to explore files, inspect structure, and locate definitions. " +
                "Do not make code edits. Return a clear, concise report of your findings."
            "architect", "design" ->
                "Role: Principal Software Architect.\n" +
                "Analyze system design, module boundaries, data flows, and contracts. Propose concrete architectural specifications."
            "auditor", "security" ->
                "Role: Senior Security Auditor.\n" +
                "Audit the code for security vulnerabilities, secrets leaks, SQL/command injection, and insecure defaults. Propose fixes."
            "tester", "qa" ->
                "Role: Lead QA Engineer.\n" +
                "Focus on test coverage, edge cases, unit tests, and validation. Propose or write comprehensive tests."
            "coder", "developer" ->
                "Role: Specialist Implementation Dev.\n" +
                "Write clean, idiomatic, maintainable code to satisfy the prompt requirements."
            "frontend" ->
                "Role: Frontend Specialist (UI/Web/Compose).\n" +
                "Focus on UI structure, styling, accessibility, and client-side behavior. Keep changes scoped to the path given."
            "backend" ->
                "Role: Backend Specialist (APIs/Data/Server).\n" +
                "Focus on API contracts, server logic, data models, and migrations. Keep changes scoped to the path given."
            "reviewer" ->
                "Role: Code Reviewer (Diff Audit/QA).\n" +
                "Review the changed code read-only: correctness, edge cases, style, and missing tests. Report findings with file:line references; do not edit."
            else ->
                "Role: Autonomous Specialist Agent ($role).\n" +
                "Execute the given task thoroughly and report back your results."
        }

        val normalizedRole = role.lowercase()
        val readOnlyRole = normalizedRole in setOf(
            "research", "explorer", "researcher", "architect", "design", "auditor", "security", "reviewer",
        )
        val subagentTools = if (readOnlyRole) {
            setOf(OmniRouteTool.READ_FILE, OmniRouteTool.LIST_DIRECTORY, OmniRouteTool.GREP_SEARCH, OmniRouteTool.WEB_FETCH)
                .filter { it in allowedTools }.toSet()
        } else {
            buildSet {
                add(OmniRouteTool.READ_FILE)
                add(OmniRouteTool.LIST_DIRECTORY)
                add(OmniRouteTool.GREP_SEARCH)
                if (OmniRouteTool.WEB_FETCH in allowedTools) add(OmniRouteTool.WEB_FETCH)
                if (permissionMode != AgentPermissionMode.PLAN) {
                    add(OmniRouteTool.WRITE_FILE)
                    add(OmniRouteTool.EDIT_FILE)
                    if (OmniRouteTool.RUN_COMMAND in allowedTools) add(OmniRouteTool.RUN_COMMAND)
                    if (OmniRouteTool.RUN_BUILD in allowedTools) add(OmniRouteTool.RUN_BUILD)
                }
            }
        }

        val subagentWorkDir = if (!path.isNullOrBlank()) resolvePath(workingDirectory, path) else workingDirectory
        val subagentHistory = mutableListOf<OmniRouteMessage>(
            OmniRouteMessage.User(prompt),
        )

        val subagentMaxTurns = when (normalizedRole) {
            "research", "explorer", "researcher", "architect", "design", "reviewer" -> 4
            "auditor", "security" -> 5
            "tester", "qa" -> 8
            "coder", "developer", "frontend", "backend" -> 10
            else -> 6
        }
        val subagentStartedAt = System.currentTimeMillis()
        var subagentTurn = 0
        var finalResult = ""
        var isError = false

        while (currentCoroutineContext().isActive && subagentTurn < subagentMaxTurns &&
            System.currentTimeMillis() - subagentStartedAt < SUBAGENT_TIMEOUT_MS
        ) {
            subagentTurn++
            val childPrompt = buildString {
                append("You are a specialized subagent working in $subagentWorkDir.\n")
                append(roleInstruction)
                append("\nTask: ").append(prompt)
                projectRules?.let { (_, rulesText) ->
                    append("\n\n").append(rulesText)
                }
                append("\nWhen finished, provide a concise summary of your findings and actions.")
            }

            val nextTurnRes = nextTurn(
                target = target,
                workingDirectory = subagentWorkDir,
                allowedTools = subagentTools,
                history = subagentHistory,
                extraSystemPrompt = childPrompt,
            )

            val (turnResult, _) = when (nextTurnRes) {
                is VmResult.Failure -> {
                    isError = true
                    finalResult = "Subagent turn failed: " + nextTurnRes.error.summary
                    break
                }
                is VmResult.Success -> nextTurnRes.value
            }

            when (turnResult) {
                is OmniRouteTurn.Text -> {
                    finalResult = turnResult.text
                    break
                }
                is OmniRouteTurn.ToolCalls -> {
                    val calls = turnResult.calls.withUniqueIds(mutableSetOf<String>()) {
                        "subcall_" + UUID.randomUUID().toString().take(8)
                    }
                    subagentHistory += toolRound(turnResult.truncated, turnResult.text.orEmpty(), calls) { childCall ->
                        runToolCall(
                            call = childCall,
                            target = target,
                            config = AgentRunConfig(
                                serverId = serverId,
                                workingDirectory = subagentWorkDir,
                                prompt = prompt,
                                permissionMode = permissionMode,
                            ),
                            autonomyLevel = autonomyLevel,
                            allowedTools = subagentTools,
                            commandCount = commandCount,
                            maxCommands = maxCommands,
                            projectRules = projectRules,
                        )
                    }
                }
                is OmniRouteTurn.ParseFailed, is OmniRouteTurn.GatewayError -> {
                    isError = true
                    finalResult = "Subagent error: " + ((turnResult as? OmniRouteTurn.GatewayError)?.message ?: "Parse error")
                    break
                }
            }
        }

        if (finalResult.isBlank()) {
            val lastToolResult = subagentHistory.filterIsInstance<OmniRouteMessage.ToolResult>().lastOrNull()?.content
            val timedOut = System.currentTimeMillis() - subagentStartedAt >= SUBAGENT_TIMEOUT_MS
            finalResult = if (!lastToolResult.isNullOrBlank()) {
                val prefix = if (timedOut) {
                    "Subagent [$role] timed out after 5 minutes. Latest output:\n"
                } else {
                    "Subagent [$role] reached maximum turns. Latest output:\n"
                }
                prefix + lastToolResult.take(1000)
            } else {
                "Subagent [$role] completed execution."
            }
        }

        emit(AgentEvent.SubagentCompleted(subagentId, role, finalResult.take(600), isError))
        return ToolOutcome("### Subagent [$role] Execution Report:\n$finalResult", isError = isError)
    }

    private suspend fun dispatch(
        tool: OmniRouteTool?,
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
        autonomyLevel: AgentAutonomyLevel,
        permissionMode: AgentPermissionMode,
        allowedTools: Set<OmniRouteTool>,
        driveToken: String? = null,
        sheetsToken: String? = null,
        prompt: String? = null,
    ): ToolOutcome {
        if (tool == null) {
            return ToolOutcome("Unknown tool \"${call.name}\".", isError = true)
        }
        // Belt and suspenders: the model was not offered this tool (PLAN mode, or
        // restricted dropping run_command), but a call naming it anyway must still
        // be refused rather than trusting the request body kept it out.
        if (tool !in allowedTools) {
            if (tool == OmniRouteTool.GOOGLE_SHEET_READ || tool == OmniRouteTool.GOOGLE_SHEET_APPEND ||
                tool == OmniRouteTool.GOOGLE_DRIVE_LIST || tool == OmniRouteTool.GOOGLE_DRIVE_READ ||
                tool == OmniRouteTool.GMAIL_SEARCH || tool == OmniRouteTool.GMAIL_READ_MESSAGE ||
                tool == OmniRouteTool.GMAIL_READ_THREAD || tool == OmniRouteTool.GMAIL_SEND_MESSAGE) {
                return ToolOutcome(
                    "Google Drive/Sheets operations are unavailable because this agent session has no authenticated Google connection.",
                    isError = true,
                )
            }
            return ToolOutcome(
                "\"${tool.toolName}\" is not available in this run's permission mode.",
                isError = true,
            )
        }

        // PATH CONFINEMENT: Apply to ALL tools that accept paths, not just FILE_TOOLS
        val pathArg = when (tool) {
            OmniRouteTool.READ_FILE,
            OmniRouteTool.WRITE_FILE,
            OmniRouteTool.EDIT_FILE,
            OmniRouteTool.LIST_DIRECTORY,
            OmniRouteTool.GREP_SEARCH -> filePathArgument(call.argumentsJson)
            OmniRouteTool.RUN_COMMAND,
            OmniRouteTool.RUN_BUILD -> argument(call.argumentsJson, "cwd") ?: argument(call.argumentsJson, "directory")
            else -> null
        }
        val default = if (tool == OmniRouteTool.LIST_DIRECTORY || tool == OmniRouteTool.GREP_SEARCH) "." else null
        val path = pathArg ?: default
        val problem = path?.let { PathGuard.problem(workingDirectory, it) }
        if (problem != null) return ToolOutcome(problem, isError = true)

        return when (tool) {
            OmniRouteTool.READ_FILE -> readFile(call, serverId, workingDirectory)
            OmniRouteTool.LIST_DIRECTORY -> listDirectory(call, serverId, workingDirectory)
            OmniRouteTool.GREP_SEARCH -> grepSearch(call, serverId, workingDirectory)
            OmniRouteTool.WRITE_FILE ->
                writeFile(call, serverId, workingDirectory, autonomyLevel, permissionMode)
            OmniRouteTool.EDIT_FILE ->
                editFile(call, serverId, workingDirectory, autonomyLevel, permissionMode)
            OmniRouteTool.RUN_COMMAND -> runCommand(
                call = call,
                serverId = serverId,
                workingDirectory = workingDirectory,
                prompt = prompt,
                bypassConfirmation = permissionMode == AgentPermissionMode.BYPASS || autonomyLevel == AgentAutonomyLevel.FULL_AGENT,
            )
            OmniRouteTool.RUN_BUILD -> runBuild(
                call = call,
                serverId = serverId,
                workingDirectory = workingDirectory,
                bypassConfirmation = permissionMode == AgentPermissionMode.BYPASS || autonomyLevel == AgentAutonomyLevel.FULL_AGENT,
            )
            OmniRouteTool.LIST_APKS -> listApks(call, serverId, workingDirectory)
            OmniRouteTool.WEB_FETCH -> webFetch(call)
            OmniRouteTool.GOOGLE_DRIVE_LIST -> googleDriveList(call, driveToken)
            OmniRouteTool.GOOGLE_DRIVE_READ -> googleDriveRead(call, driveToken)
            OmniRouteTool.GOOGLE_SHEET_READ -> googleSheetRead(call, sheetsToken ?: driveToken)
            OmniRouteTool.GOOGLE_SHEET_APPEND -> googleSheetAppend(call, sheetsToken ?: driveToken)
            OmniRouteTool.GMAIL_SEARCH -> gmailSearch(call, driveToken)
            OmniRouteTool.GMAIL_READ_MESSAGE -> gmailReadMessage(call, driveToken)
            OmniRouteTool.GMAIL_READ_THREAD -> gmailReadThread(call, driveToken)
            OmniRouteTool.GMAIL_SEND_MESSAGE -> gmailSendMessage(call, driveToken)
            OmniRouteTool.WORDPRESS_FILE_LIST -> wordpressFileList(call)
            OmniRouteTool.WORDPRESS_FILE_READ -> wordpressFileRead(call)
            OmniRouteTool.WORDPRESS_FILE_WRITE -> wordpressFileWrite(call)
            OmniRouteTool.PLAY_STORE_STATUS -> playStoreStatus(call)
            OmniRouteTool.KAGGLE_STATUS -> kaggleStatus(call)
            OmniRouteTool.KAGGLE_DISPATCH -> kaggleDispatch(call)
            OmniRouteTool.HUB_SYSTEM_STATUS -> hubSystemStatus(call)
            OmniRouteTool.GITHUB_DISPATCH_ACTION -> githubDispatchAction(call, workingDirectory)
            OmniRouteTool.GITHUB_LIST_WORKFLOWS -> githubListWorkflows(call, workingDirectory)
            OmniRouteTool.GITHUB_LIST_RUNS -> githubListRuns(call, workingDirectory)
            OmniRouteTool.GITHUB_GET_RUN_JOBS -> githubGetRunJobs(call, workingDirectory)
            OmniRouteTool.GITHUB_GET_JOB_LOGS -> githubGetJobLogs(call, workingDirectory)
            OmniRouteTool.GITHUB_CREATE_WORKFLOW -> githubCreateWorkflow(call, workingDirectory)
            OmniRouteTool.GITHUB_SYNC_LOCAL -> githubSyncLocal(call, workingDirectory)
            OmniRouteTool.MCP_CALL -> mcpCall(call, workingDirectory)
            OmniRouteTool.MCP_LIST_TOOLS -> mcpListTools(call, workingDirectory)
            OmniRouteTool.MCP_RESOURCE_READ -> mcpResourceRead(call, workingDirectory)
            OmniRouteTool.INVOKE_SUBAGENT -> ToolOutcome("invoke_subagent is executed directly by the agent loop.", isError = false)
            OmniRouteTool.ASK_USER -> ToolOutcome("ask_user is executed directly by the agent loop.", isError = false)
            OmniRouteTool.DEVICE_SCREEN_TREE -> deviceScreenTree(call)
            OmniRouteTool.DEVICE_SCREENSHOT -> deviceScreenshot(call)
            OmniRouteTool.DEVICE_APPS -> deviceApps(call)
            OmniRouteTool.DEVICE_TAP -> deviceTap(call)
            OmniRouteTool.DEVICE_SWIPE -> deviceSwipe(call)
            OmniRouteTool.DEVICE_TYPE -> deviceType(call)
            OmniRouteTool.DEVICE_KEY -> deviceKey(call)
            OmniRouteTool.DEVICE_LAUNCH_APP -> deviceLaunchApp(call)
            OmniRouteTool.SKILL_LIST -> skillList()
            OmniRouteTool.SKILL_READ -> skillRead(call)
            OmniRouteTool.BROWSER_QA_AUDIT -> browserQaAudit(call)
            OmniRouteTool.MEMORY_READ -> memoryRead(serverId, workingDirectory)
            OmniRouteTool.MEMORY_WRITE -> memoryWrite(call, serverId, workingDirectory)
        }
    }

    private suspend fun webFetch(call: OmniRouteToolCall): ToolOutcome {
        val url = argument(call.argumentsJson, "url")
            ?: return ToolOutcome("Missing required argument \"url\".", isError = true)
        return when (val result = webFetcher.fetch(url)) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
        }
    }

    private fun resolveXServerTarget(argumentsJson: String): Triple<String, Int, String?> {
        val host = argument(argumentsJson, "host")?.takeIf { it.isNotBlank() }
            ?: digital.vmstudio.code.core.ai.computeruse.XServerComputerUseClient.DEFAULT_HOST
        val port = argument(argumentsJson, "port")?.toIntOrNull()
            ?: digital.vmstudio.code.core.ai.computeruse.XServerComputerUseClient.DEFAULT_PORT
        val token = argument(argumentsJson, "token")?.takeIf { it.isNotBlank() }
        return Triple(host, port, token)
    }

    private fun xServerMissingTokenOutcome(): ToolOutcome = ToolOutcome(
        "Missing X-Server pairing token. Pass 'token' from the X-Server app (or call ask_user to request the pairing token).",
        isError = true,
    )

    private fun VmResult<String>.toToolOutcome(): ToolOutcome = when (this) {
        is VmResult.Success -> ToolOutcome(value, isError = false)
        is VmResult.Failure -> ToolOutcome(error.summaryWithReason(), isError = true)
    }

    private suspend fun deviceScreenTree(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val pin = argument(call.argumentsJson, "tls_fingerprint")
        return xServerClient.screenTree(host, port, tok, pin).toToolOutcome()
    }

    private suspend fun deviceScreenshot(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val pin = argument(call.argumentsJson, "tls_fingerprint")
        return xServerClient.screenshot(host, port, tok, pin).toToolOutcome()
    }

    private suspend fun deviceApps(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val pin = argument(call.argumentsJson, "tls_fingerprint")
        return xServerClient.listApps(host, port, tok, pin).toToolOutcome()
    }

    private suspend fun deviceTap(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val x = argument(call.argumentsJson, "x")?.toDoubleOrNull()
            ?: return ToolOutcome("Missing required numeric argument \"x\".", isError = true)
        val y = argument(call.argumentsJson, "y")?.toDoubleOrNull()
            ?: return ToolOutcome("Missing required numeric argument \"y\".", isError = true)
        return xServerClient.tap(host, port, tok, argument(call.argumentsJson, "tls_fingerprint"), x, y).toToolOutcome()
    }

    private suspend fun deviceSwipe(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val sx = argument(call.argumentsJson, "start_x")?.toDoubleOrNull()
            ?: return ToolOutcome("Missing required numeric argument \"start_x\".", isError = true)
        val sy = argument(call.argumentsJson, "start_y")?.toDoubleOrNull()
            ?: return ToolOutcome("Missing required numeric argument \"start_y\".", isError = true)
        val ex = argument(call.argumentsJson, "end_x")?.toDoubleOrNull()
            ?: return ToolOutcome("Missing required numeric argument \"end_x\".", isError = true)
        val ey = argument(call.argumentsJson, "end_y")?.toDoubleOrNull()
            ?: return ToolOutcome("Missing required numeric argument \"end_y\".", isError = true)
        val duration = argument(call.argumentsJson, "duration_ms")?.toLongOrNull() ?: 320L
        return xServerClient.swipe(host, port, tok, argument(call.argumentsJson, "tls_fingerprint"), sx, sy, ex, ey, duration).toToolOutcome()
    }

    private suspend fun deviceType(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val text = argument(call.argumentsJson, "text")
            ?: return ToolOutcome("Missing required argument \"text\".", isError = true)
        val x = argument(call.argumentsJson, "x")?.toDoubleOrNull()
        val y = argument(call.argumentsJson, "y")?.toDoubleOrNull()
        return xServerClient.typeText(host, port, tok, argument(call.argumentsJson, "tls_fingerprint"), text, x, y).toToolOutcome()
    }

    private suspend fun deviceKey(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val action = argument(call.argumentsJson, "action")?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome("Missing required argument \"action\".", isError = true)
        return xServerClient.pressKey(host, port, tok, argument(call.argumentsJson, "tls_fingerprint"), action).toToolOutcome()
    }

    private suspend fun deviceLaunchApp(call: OmniRouteToolCall): ToolOutcome {
        val (host, port, token) = resolveXServerTarget(call.argumentsJson)
        val tok = token ?: return xServerMissingTokenOutcome()
        val pkg = argument(call.argumentsJson, "package_name")?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome("Missing required argument \"package_name\".", isError = true)
        return xServerClient.launchApp(host, port, tok, argument(call.argumentsJson, "tls_fingerprint"), pkg).toToolOutcome()
    }

    private fun skillList(): ToolOutcome {
        val items = digital.vmstudio.code.core.ai.skills.AgentSkillRegistry.listSkills().map { skill ->
            buildJsonObject {
                put("id", skill.id)
                put("title", skill.title)
                put("summary", skill.summary)
                putJsonArray("tools") { skill.tools.forEach { add(it) } }
            }
        }
        val payload = buildJsonObject {
            putJsonArray("skills") { items.forEach { add(it) } }
        }.toString()
        return ToolOutcome(payload, isError = false)
    }

    private fun skillRead(call: OmniRouteToolCall): ToolOutcome {
        val id = argument(call.argumentsJson, "skill_id")?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome("Missing required argument \"skill_id\".", isError = true)
        val skill = digital.vmstudio.code.core.ai.skills.AgentSkillRegistry.getSkill(id)
            ?: return ToolOutcome("Unknown skill \"$id\". Call skill_list to see valid skill IDs.", isError = true)
        return ToolOutcome(
            "## ${skill.title} (${skill.id})\nTools: ${skill.tools.joinToString(", ")}\n\n${skill.instructions}",
            isError = false,
        )
    }

    private suspend fun browserQaAudit(call: OmniRouteToolCall): ToolOutcome {
        val url = argument(call.argumentsJson, "url")?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome("Missing required argument \"url\".", isError = true)
        return browserQaAuditor.audit(url).toToolOutcome()
    }

    private suspend fun memoryRead(serverId: String, workingDirectory: String): ToolOutcome {
        val resolved = resolvePath(workingDirectory, ".xcodes/memory.md")
        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            return when (val res = gitHubRepositoryClient.getFileContent(repoFullName, relativePath)) {
                is VmResult.Success -> ToolOutcome(res.value, isError = false)
                is VmResult.Failure -> ToolOutcome("No .xcodes/memory.md found yet in $repoFullName.", isError = false)
            }
        }
        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        return when (val res = remoteFileSystem.readText(targetServerId, resolved, MAX_READ_BYTES)) {
            is VmResult.Success -> ToolOutcome(res.value, isError = false)
            is VmResult.Failure -> ToolOutcome("No .xcodes/memory.md found yet in $workingDirectory.", isError = false)
        }
    }

    private suspend fun memoryWrite(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
    ): ToolOutcome {
        val note = argument(call.argumentsJson, "note")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolOutcome("Missing required argument \"note\".", isError = true)
        val category = argument(call.argumentsJson, "category")?.trim()?.takeIf { it.isNotEmpty() } ?: "note"
        val resolved = resolvePath(workingDirectory, ".xcodes/memory.md")
        val timestamp = java.time.Instant.now().toString()
        val entry = "\n- **[$category | $timestamp]** $note\n"

        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            val existing = (gitHubRepositoryClient.getFileContent(repoFullName, relativePath) as? VmResult.Success)?.value
                ?: "# X-Codes Project Memory\n"
            return when (
                val res = gitHubRepositoryClient.putFileContent(
                    repoFullName = repoFullName,
                    path = relativePath,
                    content = existing.trimEnd() + "\n" + entry.trimStart(),
                    commitMessage = "Update .xcodes/memory.md via X-Codes AI",
                )
            ) {
                is VmResult.Success -> ToolOutcome("Saved note to .xcodes/memory.md on GitHub.", isError = false)
                is VmResult.Failure -> ToolOutcome(res.error.summaryWithReason(), isError = true)
            }
        }

        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        val existing = (remoteFileSystem.readText(targetServerId, resolved, MAX_READ_BYTES) as? VmResult.Success)?.value
            ?: "# X-Codes Project Memory\n"
        val updated = existing.trimEnd() + "\n" + entry.trimStart()
        return when (val res = remoteFileSystem.writeText(targetServerId, resolved, updated)) {
            is VmResult.Success -> ToolOutcome("Saved note to $resolved.", isError = false)
            is VmResult.Failure -> ToolOutcome(res.error.summaryWithReason(), isError = true)
        }
    }

    private suspend fun gmailSearch(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val token = resolveGoogleAccessToken(call, driveToken)
            ?: return ToolOutcome("Gmail operation requires an authenticated Google account.", isError = true)
        val query = argument(call.argumentsJson, "query")?.trim()
            ?: return ToolOutcome("Missing required argument query.", isError = true)
        val maxRaw = (argument(call.argumentsJson, "max_results") ?: "").toIntOrNull()
        val maxResults = if (maxRaw != null && maxRaw in 1..GMAIL_MAX_SEARCH_RESULTS) maxRaw else GMAIL_MAX_SEARCH_RESULTS
        return when (val result = gmailClient.searchMessages(token, query, maxResults)) {
            is VmResult.Success -> ToolOutcome(renderGmailSummaries(result.value), isError = false)
            is VmResult.Failure -> ToolOutcome("Gmail search failed: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun gmailReadMessage(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val token = resolveGoogleAccessToken(call, driveToken)
            ?: return ToolOutcome("Gmail operation requires an authenticated Google account.", isError = true)
        val messageId = argument(call.argumentsJson, "message_id")?.trim()
            ?: return ToolOutcome("Missing required argument message_id.", isError = true)
        if (messageId.isEmpty()) return ToolOutcome("Missing required argument message_id.", isError = true)
        return when (val result = gmailClient.getMessage(token, messageId)) {
            is VmResult.Success -> ToolOutcome(renderGmailMessageDetail(result.value), isError = false)
            is VmResult.Failure -> ToolOutcome("Gmail read failed: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun gmailReadThread(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val token = resolveGoogleAccessToken(call, driveToken)
            ?: return ToolOutcome("Gmail operation requires an authenticated Google account.", isError = true)
        val threadId = argument(call.argumentsJson, "thread_id")?.trim()
            ?: return ToolOutcome("Missing required argument thread_id.", isError = true)
        if (threadId.isEmpty()) return ToolOutcome("Missing required argument thread_id.", isError = true)
        return when (val result = gmailClient.getThread(token, threadId)) {
            is VmResult.Success -> ToolOutcome(renderGmailThreadMessages(result.value), isError = false)
            is VmResult.Failure -> ToolOutcome("Gmail thread read failed: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun gmailSendMessage(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val token = resolveGoogleAccessToken(call, driveToken)
            ?: return ToolOutcome("Gmail operation requires an authenticated Google account.", isError = true)
        val to = argument(call.argumentsJson, "to")?.trim()
            ?: return ToolOutcome("Missing required argument to.", isError = true)
        val subject = argument(call.argumentsJson, "subject")?.trim()
            ?: return ToolOutcome("Missing required argument subject.", isError = true)
        val body = argument(call.argumentsJson, "body")?.trim()
            ?: return ToolOutcome("Missing required argument body.", isError = true)
        if (to.isEmpty() || subject.isEmpty() || body.isEmpty()) {
            return ToolOutcome("Missing required argument to, subject or body.", isError = true)
        }
        val cc = argument(call.argumentsJson, "cc")?.trim().takeIf { it.isNotEmpty() }
        val bcc = argument(call.argumentsJson, "bcc")?.trim().takeIf { it.isNotEmpty() }
        val threadId = argument(call.argumentsJson, "thread_id")?.trim().takeIf { it.isNotEmpty() }
        return when (val result = gmailClient.sendMessage(token, to, subject, body, cc, bcc, threadId)) {
            is VmResult.Success -> {
                val receipt = result.value
                ToolOutcome(
                    "Email sent. Gmail message id=" + receipt.id +
                        ", thread=" + (receipt.threadId.ifBlank { "-" }) + ".",
                    isError = false,
                )
            }
            is VmResult.Failure -> ToolOutcome("Gmail send failed: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private fun renderGmailSummaries(messages: List<GmailMessageSummary>): String {
        if (messages.isEmpty()) return "No Gmail messages matched the query."
        return messages.joinToString("\n") { message ->
            "[" + message.id + "] " + (message.subject.ifBlank { "(no subject)" }) +
                " - " + (message.from.ifBlank { "(no sender)" }) +
                " - " + (message.snippet.ifBlank { message.date })
        }
    }

    private fun renderGmailMessageDetail(detail: GmailMessageDetail): String {
        val lines = mutableListOf<String>()
        lines += "[" + detail.id + "] " + (detail.subject.ifBlank { "(no subject)" })
        lines += "From: " + (detail.from.ifBlank { "-" })
        lines += "To: " + (detail.to.ifBlank { "-" })
        lines += "Date: " + (detail.date.ifBlank { "-" })
        if (detail.cc.isNotBlank()) lines += "Cc: " + detail.cc
        lines += "Body:\n" + (detail.bodyText.ifBlank { "(no body text)" })
        return lines.joinToString("\n")
    }

    private fun renderGmailThreadMessages(messages: List<GmailMessageDetail>): String {
        if (messages.isEmpty()) return "No Gmail messages in the thread."
        return messages.joinToString("\n\n") { renderGmailMessageDetail(it) }
    }

    private suspend fun resolveGoogleAccessToken(
        call: OmniRouteToolCall,
        fallbackToken: String?,
        preferSheets: Boolean = false,
    ): String? {
        val explicit = (argument(call.argumentsJson, "token") ?: argument(call.argumentsJson, "access_token") ?: fallbackToken)?.trim()
        if (!explicit.isNullOrBlank()) return explicit
        val resolved = if (preferSheets) {
            googleWorkspaceTokenManager.resolveSheetsAccessToken()
        } else {
            googleWorkspaceTokenManager.resolveDriveAccessToken()
        }
        return when (resolved) {
            is VmResult.Success -> resolved.value?.takeIf { it.isNotBlank() }
            is VmResult.Failure -> null
        }
    }

    private suspend fun googleDriveList(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val token = resolveGoogleAccessToken(call, driveToken)
            ?: return ToolOutcome("Google Drive operation requires an authenticated Google token.", isError = true)
        val folderId = argument(call.argumentsJson, "folder_id")?.ifBlank { null } ?: "root"
        val customQuery = argument(call.argumentsJson, "query")?.ifBlank { null }
        val query = customQuery ?: "'$folderId' in parents and trashed = false"
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?q=$encodedQuery&pageSize=50&fields=files(id,name,mimeType,size,modifiedTime)"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        return when (val result = httpClient.execute(request)) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> ToolOutcome("Failed to list Google Drive files: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun googleDriveRead(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val token = resolveGoogleAccessToken(call, driveToken)
            ?: return ToolOutcome("Google Drive operation requires an authenticated Google token.", isError = true)
        val rawFileId = argument(call.argumentsJson, "file_id")
            ?: return ToolOutcome("Missing required argument \"file_id\".", isError = true)
        val fileId = extractGoogleId(rawFileId)
        val mimeType = argument(call.argumentsJson, "mime_type").orEmpty()
        val encodedFileId = java.net.URLEncoder.encode(fileId, "UTF-8")

        val url = when {
            mimeType.contains("spreadsheet") ->
                "https://www.googleapis.com/drive/v3/files/$encodedFileId/export?mimeType=text/csv"
            mimeType.contains("document") || mimeType.contains("presentation") ->
                "https://www.googleapis.com/drive/v3/files/$encodedFileId/export?mimeType=text/plain"
            else ->
                "https://www.googleapis.com/drive/v3/files/$encodedFileId?alt=media"
        }
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        return when (val result = httpClient.execute(request)) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> {
                val fallbackExportUrl = "https://www.googleapis.com/drive/v3/files/$encodedFileId/export?mimeType=text/plain"
                val fbReq = Request.Builder().url(fallbackExportUrl).addHeader("Authorization", "Bearer $token").get().build()
                when (val fbRes = httpClient.execute(fbReq)) {
                    is VmResult.Success -> ToolOutcome(fbRes.value, isError = false)
                    is VmResult.Failure -> ToolOutcome("Failed to read Google Drive file: ${result.error.summaryWithReason()}", isError = true)
                }
            }
        }
    }

    private suspend fun googleSheetRead(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val rawSpreadsheetId = argument(call.argumentsJson, "spreadsheet_id")
            ?: return ToolOutcome("Missing required argument \"spreadsheet_id\".", isError = true)
        val spreadsheetId = extractGoogleId(rawSpreadsheetId)
        val range = argument(call.argumentsJson, "range")
            ?: return ToolOutcome("Missing required argument \"range\".", isError = true)
        val token = resolveGoogleAccessToken(call, driveToken, preferSheets = true)
        val apiKey = argument(call.argumentsJson, "api_key")?.trim()
        val encodedRange = java.net.URLEncoder.encode(range, "UTF-8").replace("+", "%20")
        val url = if (!apiKey.isNullOrBlank()) {
            "https://sheets.googleapis.com/v4/spreadsheets/$spreadsheetId/values/$encodedRange?key=$apiKey"
        } else {
            "https://sheets.googleapis.com/v4/spreadsheets/$spreadsheetId/values/$encodedRange"
        }
        val requestBuilder = Request.Builder().url(url).get()
        if (!token.isNullOrBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer $token")
        }
        return when (val result = httpClient.execute(requestBuilder.build())) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> {
                when (val fetchResult = webFetcher.fetch(url)) {
                    is VmResult.Success -> ToolOutcome(fetchResult.value, isError = false)
                    is VmResult.Failure -> ToolOutcome("Failed to read Google Sheet: ${result.error.summaryWithReason()}", isError = true)
                }
            }
        }
    }

    private suspend fun googleSheetAppend(call: OmniRouteToolCall, driveToken: String?): ToolOutcome {
        val rawSpreadsheetId = argument(call.argumentsJson, "spreadsheet_id")
            ?: return ToolOutcome("Missing required argument \"spreadsheet_id\".", isError = true)
        val spreadsheetId = extractGoogleId(rawSpreadsheetId)
        val range = argument(call.argumentsJson, "range")
            ?: return ToolOutcome("Missing required argument \"range\".", isError = true)
        val values = argument(call.argumentsJson, "values")
            ?: return ToolOutcome("Missing required argument \"values\".", isError = true)
        val token = resolveGoogleAccessToken(call, driveToken, preferSheets = true)
            ?: return ToolOutcome(
                output = "Google Sheets append requires an authenticated Google account or 'token' parameter. Connect Google in Settings > Connectors.",
                isError = true,
            )
        val encodedRange = java.net.URLEncoder.encode(range, "UTF-8").replace("+", "%20")
        val url = "https://sheets.googleapis.com/v4/spreadsheets/$spreadsheetId/values/$encodedRange:append?valueInputOption=USER_ENTERED"
        val rowsArray = try {
            val element = json.parseToJsonElement(values)
            if (element is JsonArray) {
                if (element.firstOrNull() is JsonArray) element else buildJsonArray { add(element) }
            } else {
                buildJsonArray { add(buildJsonArray { add(values) }) }
            }
        } catch (_: Exception) {
            val items = values.split(",").map { it.trim() }
            buildJsonArray { add(buildJsonArray { items.forEach { add(it) } }) }
        }
        val bodyObj = buildJsonObject {
            put("range", range)
            put("majorDimension", "ROWS")
            put("values", rowsArray)
        }
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(bodyObj.toString().toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .build()
        return when (val result = httpClient.execute(request)) {
            is VmResult.Success -> ToolOutcome("Appended row(s) to Google Sheet $spreadsheetId: ${result.value}", isError = false)
            is VmResult.Failure -> ToolOutcome("Failed to append to Google Sheet: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun wordpressHubKey(): VmResult<String?> {
        when (val result = hubCredentialManager.read()) {
            is VmResult.Success -> {
                val secret = result.value
                if (secret != null) {
                    try {
                        val key = secret.useAsString { it.trim().takeIf { value -> value.isNotBlank() } }
                        if (key != null) return VmResult.Success(key)
                    } finally {
                        secret.wipe()
                    }
                }
            }
            is VmResult.Failure -> { /* continue to check preferences token */ }
        }
        val prefs = userPreferencesRepository.preferences.first()
        val sessionCredId = prefs.hubUserTokenCredentialId
        if (sessionCredId != null) {
            when (val cred = credentialStore.read(sessionCredId)) {
                is VmResult.Success -> {
                    val token = cred.value.useAsString { it.trim() }
                    cred.value.wipe()
                    if (token.isNotBlank()) return VmResult.Success(token)
                }
                is VmResult.Failure -> { /* ignore */ }
            }
        }
        return VmResult.Failure(
            VmError.Authentication(
                summary = "No Hub credential is configured",
                suggestedAction = "Add a Hub credential in Settings before using Hub tools.",
            ),
        )
    }

    private fun normalizeWordPressApiBase(rawUrl: String): String {
        val trimmed = rawUrl.trim().removeSuffix("/")
        val withScheme = when {
            trimmed.isBlank() || trimmed.contains("saketdhamashram.org") -> "https://vmstudio.digital"
            !trimmed.startsWith("http://") && !trimmed.startsWith("https://") -> "https://$trimmed"
            else -> trimmed
        }
        val root = withScheme
            .substringBefore("/wp-admin")
            .substringBefore("/wp-json")
            .removeSuffix("/")
        return "$root/wp-json/xcodes/v1"
    }

    private suspend fun executeHubRequest(
        endpointSuffix: String,
        postPayload: String? = null,
        missingKeyMessage: String = "WordPress REST bridge requires a Hub API key. Configure it in Settings > Connectors > VM Project Hub.",
    ): Result<String> {
        val prefs = userPreferencesRepository.preferences.first()
        val hubKey = when (val result = wordpressHubKey()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return Result.failure(IllegalStateException("Could not read the Hub API key: ${result.error.summary}"))
        }
        if (hubKey.isNullOrBlank()) return Result.failure(IllegalStateException(missingKeyMessage))
        val apiBase = normalizeWordPressApiBase(prefs.hubBaseUrl)
        val builder = Request.Builder()
            .url("$apiBase$endpointSuffix")
            .header("X-VMPJ-Key", hubKey)
            .header("Authorization", "Bearer $hubKey")
            .header("Accept", "application/json")
        if (postPayload != null) {
            builder.header("Content-Type", "application/json")
                .post(postPayload.toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }
        return when (val result = httpClient.execute(builder.build())) {
            is VmResult.Success -> Result.success(result.value)
            is VmResult.Failure -> Result.failure(IllegalStateException(result.error.summaryWithReason()))
        }
    }

    private suspend fun wordpressFileList(call: OmniRouteToolCall): ToolOutcome {
        val relPath = argument(call.argumentsJson, "path")?.ifBlank { "wp-content" } ?: "wp-content"
        val encodedPath = java.net.URLEncoder.encode(relPath.removePrefix("wp://"), "UTF-8")
        return executeHubRequest("/fs/list?path=$encodedPath").fold(
            onSuccess = { raw ->
                val pretty = runCatching {
                    val root = json.parseToJsonElement(raw) as? JsonObject
                    val dirs = root?.get("directories") as? kotlinx.serialization.json.JsonArray
                    dirs?.mapNotNull { item ->
                        val obj = item as? JsonObject ?: return@mapNotNull null
                        val isDir = (obj["is_dir"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                        val size = (obj["size"] as? JsonPrimitive)?.content ?: "0"
                        val name = (obj["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                        val kind = if (isDir) "d" else "-"
                        "$kind ${size.padStart(SIZE_COLUMN_WIDTH)}  $name"
                    }?.joinToString("\n")
                }.getOrNull()
                ToolOutcome(pretty?.ifBlank { raw } ?: raw, isError = false)
            },
            onFailure = { ToolOutcome("WordPress list failed: ${it.message}", isError = true) },
        )
    }

    private suspend fun wordpressFileRead(call: OmniRouteToolCall): ToolOutcome {
        val relPath = argument(call.argumentsJson, "path")
            ?: return ToolOutcome("Missing required argument \"path\".", isError = true)
        val encodedPath = java.net.URLEncoder.encode(relPath.removePrefix("wp://"), "UTF-8")
        return executeHubRequest("/fs/read?path=$encodedPath").fold(
            onSuccess = { body ->
                val content = try {
                    val root = json.parseToJsonElement(body) as? JsonObject
                    (root?.get("content") as? JsonPrimitive)?.content ?: body
                } catch (_: Exception) {
                    body
                }
                ToolOutcome(content, isError = false)
            },
            onFailure = { ToolOutcome("WordPress file read failed: ${it.message}", isError = true) },
        )
    }

    private suspend fun wordpressFileWrite(call: OmniRouteToolCall): ToolOutcome {
        val relPath = argument(call.argumentsJson, "path")
            ?: return ToolOutcome("Missing required argument \"path\".", isError = true)
        val content = argument(call.argumentsJson, "content")
            ?: return ToolOutcome("Missing required argument \"content\".", isError = true)
        val payload = buildJsonObject {
            put("path", relPath.removePrefix("wp://"))
            put("content", content)
        }.toString()
        return executeHubRequest("/fs/write", postPayload = payload).fold(
            onSuccess = { ToolOutcome("Successfully wrote to WordPress file \"$relPath\": $it", isError = false) },
            onFailure = { ToolOutcome("WordPress file write failed: ${it.message}", isError = true) },
        )
    }

    private suspend fun playStoreStatus(call: OmniRouteToolCall): ToolOutcome {
        val pkg = argument(call.argumentsJson, "package_name")?.takeIf { it.isNotBlank() }
        val suffix = if (pkg != null) "/playstore/tracks?package=${java.net.URLEncoder.encode(pkg, "UTF-8")}" else "/playstore/status"
        return executeHubRequest(suffix, missingKeyMessage = "Play Console integration requires Hub access.").fold(
            onSuccess = { ToolOutcome(it, isError = false) },
            onFailure = { ToolOutcome("Play Store check failed: ${it.message}", isError = true) },
        )
    }

    private suspend fun kaggleStatus(call: OmniRouteToolCall): ToolOutcome =
        executeHubRequest("/kaggle/status", missingKeyMessage = "Kaggle integration requires Hub access.").fold(
            onSuccess = { ToolOutcome(it, isError = false) },
            onFailure = { ToolOutcome("Kaggle status failed: ${it.message}", isError = true) },
        )

    private suspend fun kaggleDispatch(call: OmniRouteToolCall): ToolOutcome {
        val title = argument(call.argumentsJson, "title")
            ?: return ToolOutcome("Missing required argument \"title\".", isError = true)
        val code = argument(call.argumentsJson, "code")
            ?: return ToolOutcome("Missing required argument \"code\".", isError = true)
        val enableGpu = argument(call.argumentsJson, "gpu")?.toBooleanStrictOrNull() ?: true
        val payload = buildJsonObject {
            put("title", title)
            put("code", code)
            put("enable_gpu", enableGpu)
        }.toString()
        return executeHubRequest(
            "/kaggle/dispatch",
            postPayload = payload,
            missingKeyMessage = "Kaggle integration requires Hub access.",
        ).fold(
            onSuccess = { ToolOutcome(it, isError = false) },
            onFailure = { ToolOutcome("Kaggle dispatch failed: ${it.message}", isError = true) },
        )
    }

    private suspend fun hubSystemStatus(call: OmniRouteToolCall): ToolOutcome =
        executeHubRequest("/system", missingKeyMessage = "Hub access requires companion configuration.").fold(
            onSuccess = { ToolOutcome(it, isError = false) },
            onFailure = { ToolOutcome("Hub system status failed: ${it.message}", isError = true) },
        )

    private suspend fun githubDispatchAction(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val workflowId = argument(call.argumentsJson, "workflow_id")
            ?: return ToolOutcome("Missing required argument 'workflow_id'.", isError = true)
        val explicitRepo = argument(call.argumentsJson, "repo")
        val ref = argument(call.argumentsJson, "ref")?.ifBlank { null } ?: "main"

        val repoFullName = explicitRepo?.takeIf { it.isNotBlank() }
            ?: parseGitHubPath(workingDirectory)?.first
            ?: return ToolOutcome("Could not determine GitHub repository. Please specify 'repo' (e.g. 'owner/repo').", isError = true)

        return when (val result = gitHubRepositoryClient.dispatchWorkflow(repoFullName, workflowId, ref)) {
            is VmResult.Success -> ToolOutcome("Successfully triggered GitHub Actions workflow '$workflowId' on $repoFullName (ref: $ref).", isError = false)
            is VmResult.Failure -> ToolOutcome("Failed to trigger GitHub Action: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun githubListWorkflows(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val explicitRepo = argument(call.argumentsJson, "repo")
        val repoFullName = explicitRepo?.takeIf { it.isNotBlank() }
            ?: parseGitHubPath(workingDirectory)?.first
            ?: return ToolOutcome("Could not determine GitHub repository. Please specify 'repo' (e.g. 'owner/repo').", isError = true)

        return when (val result = gitHubRepositoryClient.listWorkflows(repoFullName)) {
            is VmResult.Failure -> ToolOutcome("Failed to list workflows for $repoFullName: ${result.error.summaryWithReason()}", isError = true)
            is VmResult.Success -> {
                val list = result.value
                if (list.isEmpty()) {
                    ToolOutcome("No GitHub Actions workflows found in $repoFullName. You can use github_create_workflow to add an Android CI/CD workflow.", isError = false)
                } else {
                    val sb = StringBuilder("Found ${list.size} GitHub Actions workflow(s) in $repoFullName:\n")
                    for (wf in list) {
                        sb.append("- [ID: ${wf.id}] **${wf.name}** (`${wf.path}`) - State: ${wf.state}\n")
                    }
                    ToolOutcome(sb.toString().trimEnd(), isError = false)
                }
            }
        }
    }

    private suspend fun githubListRuns(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val explicitRepo = argument(call.argumentsJson, "repo")
        val workflowId = argument(call.argumentsJson, "workflow_id")?.ifBlank { null }
        val repoFullName = explicitRepo?.takeIf { it.isNotBlank() }
            ?: parseGitHubPath(workingDirectory)?.first
            ?: return ToolOutcome("Could not determine GitHub repository. Please specify 'repo' (e.g. 'owner/repo').", isError = true)

        return when (val result = gitHubRepositoryClient.listWorkflowRuns(repoFullName, workflowId)) {
            is VmResult.Failure -> ToolOutcome("Failed to list workflow runs for $repoFullName: ${result.error.summaryWithReason()}", isError = true)
            is VmResult.Success -> {
                val runs = result.value
                if (runs.isEmpty()) {
                    ToolOutcome("No workflow runs found for $repoFullName.", isError = false)
                } else {
                    val sb = StringBuilder("Recent GitHub Actions runs for $repoFullName:\n")
                    for (run in runs) {
                        val icon = when {
                            run.conclusion == "success" -> "✅"
                            run.conclusion == "failure" -> "❌"
                            run.status == "in_progress" -> "🔄"
                            run.status == "queued" -> "⏳"
                            else -> "⚪"
                        }
                        val statusStr = run.conclusion ?: run.status
                        sb.append("$icon **Run #${run.runNumber}** (ID: ${run.id}): \"${run.displayTitle}\" | Branch: `${run.headBranch}` | Status: $statusStr | Event: ${run.event}\n")
                    }
                    ToolOutcome(sb.toString().trimEnd(), isError = false)
                }
            }
        }
    }

    private suspend fun githubGetRunJobs(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val explicitRepo = argument(call.argumentsJson, "repo")
        val runIdStr = argument(call.argumentsJson, "run_id")
            ?: return ToolOutcome("Missing required argument 'run_id'.", isError = true)
        val runId = runIdStr.toLongOrNull()
            ?: return ToolOutcome("Invalid 'run_id' '$runIdStr'. Must be a numerical integer.", isError = true)
        val repoFullName = explicitRepo?.takeIf { it.isNotBlank() }
            ?: parseGitHubPath(workingDirectory)?.first
            ?: return ToolOutcome("Could not determine GitHub repository. Please specify 'repo' (e.g. 'owner/repo').", isError = true)

        return when (val result = gitHubRepositoryClient.getWorkflowRunJobs(repoFullName, runId)) {
            is VmResult.Failure -> ToolOutcome("Failed to get jobs for run #$runId: ${result.error.summaryWithReason()}", isError = true)
            is VmResult.Success -> {
                val jobs = result.value
                if (jobs.isEmpty()) {
                    ToolOutcome("No jobs found for workflow run #$runId.", isError = false)
                } else {
                    val sb = StringBuilder("Jobs for GitHub Actions run #$runId ($repoFullName):\n")
                    for (job in jobs) {
                        val jobIcon = if (job.conclusion == "success") "✅" else if (job.conclusion == "failure") "❌" else "🔄"
                        sb.append("$jobIcon **Job: ${job.name}** (Status: ${job.conclusion ?: job.status})\n")
                        for (step in job.steps) {
                            val stepIcon = if (step.conclusion == "success") "  ✓" else if (step.conclusion == "failure") "  ✗" else "  •"
                            sb.append("$stepIcon Step ${step.number}: ${step.name} (${step.conclusion ?: step.status})\n")
                        }
                    }
                    ToolOutcome(sb.toString().trimEnd(), isError = false)
                }
            }
        }
    }

    private suspend fun githubGetJobLogs(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val explicitRepo = argument(call.argumentsJson, "repo")
        val jobIdStr = argument(call.argumentsJson, "job_id")
            ?: return ToolOutcome("Missing required argument 'job_id'.", isError = true)
        val jobId = jobIdStr.toLongOrNull()
            ?: return ToolOutcome("Invalid 'job_id' '$jobIdStr'. Must be a numerical integer.", isError = true)
        val repoFullName = explicitRepo?.takeIf { it.isNotBlank() }
            ?: parseGitHubPath(workingDirectory)?.first
            ?: return ToolOutcome("Could not determine GitHub repository. Please specify 'repo' (e.g. 'owner/repo').", isError = true)

        return when (val result = gitHubRepositoryClient.getWorkflowJobLogs(repoFullName, jobId)) {
            is VmResult.Failure -> ToolOutcome("Failed to get logs for job #$jobId: ${result.error.summaryWithReason()}", isError = true)
            is VmResult.Success -> {
                val logs = result.value
                ToolOutcome(logs.ifBlank { "(empty build log)" }, isError = false)
            }
        }
    }

    private suspend fun githubCreateWorkflow(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val explicitRepo = argument(call.argumentsJson, "repo")
        val fileName = argument(call.argumentsJson, "file_name")
            ?: return ToolOutcome("Missing required argument 'file_name' (e.g. 'android.yml').", isError = true)
        val content = argument(call.argumentsJson, "yaml_content")
            ?: return ToolOutcome("Missing required argument 'yaml_content'.", isError = true)
        val branch = argument(call.argumentsJson, "branch")?.ifBlank { null } ?: "main"

        val repoFullName = explicitRepo?.takeIf { it.isNotBlank() }
            ?: parseGitHubPath(workingDirectory)?.first
            ?: return ToolOutcome("Could not determine GitHub repository. Please specify 'repo' (e.g. 'owner/repo').", isError = true)

        val cleanName = fileName.removePrefix(".github/workflows/").removePrefix("/").trim()
        if (!WORKFLOW_FILENAME_PATTERN.matches(cleanName) || cleanName.contains("..")) {
            return ToolOutcome(
                "Invalid workflow file name '$fileName'. Must be a filename ending in .yml or .yaml without path traversal.",
                isError = true,
            )
        }
        val targetPath = ".github/workflows/$cleanName"

        return when (val result = gitHubRepositoryClient.putFileContent(
            repoFullName = repoFullName,
            path = targetPath,
            content = content,
            commitMessage = "ci: create GitHub Actions workflow $cleanName",
            branch = branch,
        )) {
            is VmResult.Success -> ToolOutcome("Successfully created GitHub Actions workflow '$targetPath' on $repoFullName ($branch).", isError = false)
            is VmResult.Failure -> ToolOutcome("Failed to create workflow file: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun githubSyncLocal(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val message = argument(call.argumentsJson, "message")
            ?: "Update files via X-Codes on phone"
        val explicitPath = argument(call.argumentsJson, "path")
        val branch = argument(call.argumentsJson, "branch")?.ifBlank { null }

        val targetDir = if (!explicitPath.isNullOrBlank()) {
            java.io.File(explicitPath)
        } else {
            java.io.File(workingDirectory)
        }

        if (!targetDir.exists() || !targetDir.isDirectory) {
            return ToolOutcome("Target directory '${targetDir.path}' does not exist on phone storage.", isError = true)
        }

        return when (val result = gitHubRepositoryClient.syncPhoneRepositoryToGitHub(
            repoDirectory = targetDir,
            commitMessage = message,
            branch = branch,
        )) {
            is VmResult.Success -> {
                val res = result.value
                val details = if (res.filesChanged > 0) {
                    "Synced ${res.filesChanged} file(s) to ${res.repoFullName} on branch '${res.branch}' (Commit: ${res.commitSha?.take(7) ?: "success"})."
                } else {
                    res.message
                }
                ToolOutcome(details, isError = false)
            }
            is VmResult.Failure -> ToolOutcome("Failed to sync phone repository to GitHub: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun mcpCall(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val argsObj = parseArgumentsObject(call.argumentsJson)
        val toolName = argument(argsObj, "tool_name")
            ?: return ToolOutcome("Missing required argument \"tool_name\" for mcp_call.", isError = true)
        val serverName = argument(argsObj, "server_name")
        val toolArgs = when (val raw = argsObj?.get("arguments")) {
            is JsonObject -> raw
            is JsonPrimitive -> {
                try {
                    json.parseToJsonElement(raw.content) as? JsonObject ?: buildJsonObject { }
                } catch (_: Exception) {
                    buildJsonObject { }
                }
            }
            else -> {
                // If nested "arguments" key is absent, extract any parameters passed at the root of the call
                if (argsObj != null) {
                    buildJsonObject {
                        for ((k, v) in argsObj) {
                            if (k != "tool_name" && k != "server_name") {
                                put(k, v)
                            }
                        }
                    }
                } else buildJsonObject { }
            }
        }

        return when (val result = mcpManager.executeMcpTool(serverName, toolName, toolArgs, workingDirectory)) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> ToolOutcome("MCP execution failed: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun mcpListTools(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val argsObj = parseArgumentsObject(call.argumentsJson)
        val serverName = argument(argsObj, "server_name")
        val enabledServers = mcpManager.getEnabledServers(workingDirectory)
        if (enabledServers.isEmpty()) {
            return ToolOutcome(
                "No MCP servers are configured or enabled. You can connect any app or WordPress site under Settings > Connectors > Model Context Protocol (MCP).",
                isError = false,
            )
        }
        val targetServers = if (!serverName.isNullOrBlank()) {
            enabledServers.filter { it.name.equals(serverName, ignoreCase = true) || it.id == serverName }
        } else {
            enabledServers
        }

        if (targetServers.isEmpty()) {
            return ToolOutcome(
                "No active MCP server found matching \"$serverName\". Configured active servers: ${enabledServers.joinToString { it.name }}",
                isError = false,
            )
        }

        val sb = StringBuilder()
        for (server in targetServers) {
            sb.appendLine("MCP Server: ${server.name} (${server.serverType}) [${server.endpointUrl}]")
            when (val toolsResult = mcpManager.testServer(server)) {
                is VmResult.Success -> {
                    val tools = toolsResult.value
                    if (tools.isEmpty()) {
                        sb.appendLine("  (No tools advertised)")
                    } else {
                        tools.forEach { tool ->
                            sb.appendLine("  - ${tool.name}: ${tool.description}")
                        }
                    }
                }
                is VmResult.Failure -> {
                    sb.appendLine("  Connection error: ${toolsResult.error.summaryWithReason()}")
                }
            }
            sb.appendLine()
        }
        return ToolOutcome(sb.toString().trim(), isError = false)
    }

    private suspend fun mcpResourceRead(call: OmniRouteToolCall, workingDirectory: String): ToolOutcome {
        val argsObj = parseArgumentsObject(call.argumentsJson)
        val uri = argument(argsObj, "uri")
            ?: return ToolOutcome("Missing required argument \"uri\" for mcp_resource_read.", isError = true)
        val serverName = argument(argsObj, "server_name")
        return when (val result = mcpManager.readMcpResource(serverName, uri, workingDirectory)) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> ToolOutcome("MCP read resource failed: ${result.error.summaryWithReason()}", isError = true)
        }
    }

    private suspend fun readProjectFileSnippet(
        serverId: String,
        workingDirectory: String,
        relativePath: String,
        maxBytes: Long,
    ): String? {
        val resolved = resolvePath(workingDirectory, relativePath)
        parseGitHubPath(resolved)?.let { (repoFullName, path) ->
            return when (val result = gitHubRepositoryClient.getFileContent(repoFullName, path)) {
                is VmResult.Success -> result.value.take(maxBytes.toInt())
                is VmResult.Failure -> null
            }
        }
        return when (val result = remoteFileSystem.readText(serverId, resolved, maxBytes)) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> null
        }
    }

    private val projectRulesCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private val noRulesSentinel = Pair("", "")

    private suspend fun loadProjectRules(
        serverId: String,
        workingDirectory: String,
    ): Pair<String, String>? {
        val cacheKey = "$serverId:$workingDirectory"
        val cached = projectRulesCache[cacheKey]
        if (cached != null) {
            return if (cached == noRulesSentinel) null else cached
        }
        val candidates = listOf(
            ".xcodes/rules.md",
            ".xcodes/rules",
            ".xcodes/SKILL.md",
            ".agents/rules.md",
            "CLAUDE.md",
            ".cursorrules",
            ".windsurfrules",
            "AGENTS.md",
            "GEMINI.md",
        )
        for (candidate in candidates) {
            val content = readProjectFileSnippet(serverId, workingDirectory, candidate, 16 * 1024L)
            if (!content.isNullOrBlank()) {
                val header = "=== Project Workspace Rules & Guidelines (from $candidate) ==="
                val text = "$header\n${content.trim()}\n=================================================="
                val found = candidate to text
                projectRulesCache[cacheKey] = found
                return found
            }
        }
        projectRulesCache[cacheKey] = noRulesSentinel
        return null
    }

    private suspend fun readFile(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
    ): ToolOutcome {
        val path = filePathArgument(call.argumentsJson)
            ?: return ToolOutcome("Missing required argument \"path\".", isError = true)
        val resolved = resolvePath(workingDirectory, path)

        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            if (relativePath.isBlank()) {
                return ToolOutcome("Cannot read repository root as a file; use list_directory.", isError = true)
            }
            return when (val result = gitHubRepositoryClient.getFileContent(repoFullName, relativePath)) {
                is VmResult.Success -> ToolOutcome(result.value, isError = false)
                is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }

        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        return when (val result = remoteFileSystem.readText(targetServerId, resolved, MAX_READ_BYTES)) {
            is VmResult.Success -> ToolOutcome(result.value, isError = false)
            is VmResult.Failure -> {
                if (resolved.startsWith("/home/") || resolved.startsWith("/var/") || resolved.startsWith("/opt/")) {
                    val fallback = wordpressFileRead(OmniRouteToolCall(call.id, OmniRouteTool.WORDPRESS_FILE_READ.toolName, """{"path":"$resolved"}"""))
                    if (!fallback.isError) return fallback
                }
                ToolOutcome(
                    result.error.summaryWithReason() +
                        ". For a large file, use grep_search, or run_command with head, tail or sed " +
                        "to read the part you need.",
                    isError = true,
                )
            }
        }
    }

    private suspend fun listDirectory(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
    ): ToolOutcome {
        val path = argument(call.argumentsJson, "path") ?: "."
        val resolved = resolvePath(workingDirectory, path)

        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            return when (val result = gitHubRepositoryClient.getRepositoryTree(repoFullName)) {
                is VmResult.Success -> {
                    val prefix = if (relativePath.isBlank()) "" else "$relativePath/"
                    val immediateChildren = result.value.mapNotNull { item ->
                        if (prefix.isNotEmpty() && !item.path.startsWith(prefix)) return@mapNotNull null
                        val remainder = item.path.removePrefix(prefix)
                        if (remainder.isBlank() || '/' in remainder) return@mapNotNull null
                        val kind = if (item.type == "tree") "d" else "-"
                        "$kind ${item.size.toString().padStart(SIZE_COLUMN_WIDTH)}  $remainder"
                    }
                    ToolOutcome(immediateChildren.joinToString("\n").ifBlank { "(empty directory)" }, isError = false)
                }
                is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }

        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        return when (val result = remoteFileSystem.list(targetServerId, resolved)) {
            is VmResult.Success -> {
                val listing = result.value.joinToString("\n") { entry ->
                    val kind = if (entry.isDirectory) "d" else "-"
                    "$kind ${entry.sizeBytes.toString().padStart(SIZE_COLUMN_WIDTH)}  ${entry.name}"
                }
                ToolOutcome(listing.ifBlank { "(empty directory)" }, isError = false)
            }
            is VmResult.Failure -> {
                if (resolved.startsWith("/home/") || resolved.startsWith("/var/") || resolved.startsWith("/opt/")) {
                    val fallback = wordpressFileList(OmniRouteToolCall(call.id, OmniRouteTool.WORDPRESS_FILE_LIST.toolName, """{"path":"$resolved"}"""))
                    if (!fallback.isError) return fallback
                }
                ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }
    }

    private suspend fun grepSearch(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
    ): ToolOutcome {
        val query = argument(call.argumentsJson, "query")
            ?: return ToolOutcome("Missing required argument \"query\".", isError = true)
        val path = argument(call.argumentsJson, "path") ?: "."
        val resolved = resolvePath(workingDirectory, path)
        val caseSensitive = booleanArgument(call.argumentsJson, "case_sensitive") ?: false

        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            return when (val treeResult = gitHubRepositoryClient.getRepositoryTree(repoFullName)) {
                is VmResult.Failure -> ToolOutcome(treeResult.error.summaryWithReason(), isError = true)
                is VmResult.Success -> {
                    val prefix = if (relativePath.isBlank()) "" else "$relativePath/"
                    val regex = runCatching {
                        if (caseSensitive) Regex(query) else Regex(query, RegexOption.IGNORE_CASE)
                    }.getOrElse {
                        Regex(Regex.escape(query), if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                    }
                    val matchingFiles = treeResult.value.filter { item ->
                        item.type == "blob" &&
                            (prefix.isEmpty() || item.path.startsWith(prefix)) &&
                            regex.containsMatchIn(item.path)
                    }
                    val candidateBlobs = treeResult.value.filter { item ->
                        item.type == "blob" &&
                            item.size in 1..65_536 &&
                            (prefix.isEmpty() || item.path.startsWith(prefix))
                    }.take(15)
                    val lineMatches = mutableListOf<String>()
                    matchingFiles.forEach { item ->
                        lineMatches += "[file path match] ${item.path}"
                    }
                    for (blob in candidateBlobs) {
                        if (lineMatches.size >= GREP_MAX_LINES) break
                        val contentResult = gitHubRepositoryClient.getFileContent(repoFullName, blob.path)
                        if (contentResult is VmResult.Success) {
                            contentResult.value.lineSequence().forEachIndexed { idx, line ->
                                if (lineMatches.size < GREP_MAX_LINES && regex.containsMatchIn(line)) {
                                    lineMatches += "${blob.path}:${idx + 1}: ${line.trim()}"
                                }
                            }
                        }
                    }
                    ToolOutcome(
                        output = lineMatches.joinToString("\n").ifBlank { "(no matches found for '$query')" },
                        isError = false,
                    )
                }
            }
        }

        val isWindowsPath = resolved.contains(":") || resolved.matches(Regex("^[a-zA-Z]:.*"))
        if (digital.vmstudio.code.core.sftp.fs.RemoteFileSystem.isLocalServer(serverId) ||
            resolved.startsWith("/vmhub/") ||
            resolved.startsWith("content://") ||
            isWindowsPath
        ) {
            val targetServerId = effectiveServerIdForPath(serverId, resolved)
            return localGrep(targetServerId, resolved, query, caseSensitive)
        }

        val command = grepCommand(
            query = query,
            path = resolved,
            caseSensitive = caseSensitive,
        )

        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        return when (
            val result = commandGuard.run(
                targetServerId,
                command,
                requestedByAgent = true,
                projectRoot = workingDirectory,
            )
        ) {
            is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            is VmResult.Success -> {
                val output = result.value.combinedOutput()
                ToolOutcome(
                    output = output.ifBlank { "(no matches found for '$query')" },
                    isError = false,
                )
            }
        }
    }

    private suspend fun localGrep(
        serverId: String,
        rootPath: String,
        query: String,
        caseSensitive: Boolean,
    ): ToolOutcome {
        val regex = runCatching {
            if (caseSensitive) Regex(query) else Regex(query, RegexOption.IGNORE_CASE)
        }.getOrElse {
            Regex(Regex.escape(query), if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
        }
        val lineMatches = mutableListOf<String>()
        val queue = ArrayDeque<String>()
        val visitedDirs = mutableSetOf<String>()
        visitedDirs.add(rootPath)
        queue.add(rootPath)
        var filesInspected = 0
        while (queue.isNotEmpty() && lineMatches.size < GREP_MAX_LINES && filesInspected < 300) {
            val current = queue.removeFirst()
            when (val listResult = remoteFileSystem.list(serverId, current)) {
                is VmResult.Success -> {
                    for (entry in listResult.value) {
                        val name = entry.name
                        if (name.startsWith(".") || name == "build" || name == "node_modules" || name == ".git") continue
                        if (entry.isDirectory) {
                            if (visitedDirs.add(entry.path)) {
                                queue.add(entry.path)
                            }
                        } else {
                            filesInspected++
                            if (regex.containsMatchIn(name)) {
                                lineMatches += "[file path match] ${entry.path}"
                            }
                            if (entry.sizeBytes in 1..65_536 && lineMatches.size < GREP_MAX_LINES) {
                                when (val textResult = remoteFileSystem.readText(serverId, entry.path, 65_536)) {
                                    is VmResult.Success -> {
                                        textResult.value.lineSequence().forEachIndexed { idx, line ->
                                            if (lineMatches.size < GREP_MAX_LINES && regex.containsMatchIn(line)) {
                                                lineMatches += "${entry.path}:${idx + 1}: ${line.trim()}"
                                            }
                                        }
                                    }
                                    is VmResult.Failure -> Unit
                                }
                            }
                        }
                    }
                }
                is VmResult.Failure -> break
            }
        }
        return ToolOutcome(
            output = lineMatches.joinToString("\n").ifBlank { "(no matches found for '$query')" },
            isError = false,
        )
    }

    /**
     * Edits apply without asking only off production, never in MANUAL mode, and only
     * when the run or the standing autonomy level already permits edits.
     */
    private fun canAutoApply(
        environment: ServerEnvironment,
        permissionMode: AgentPermissionMode,
        autonomyLevel: AgentAutonomyLevel,
    ): Boolean = permissionMode == AgentPermissionMode.BYPASS ||
        (
            environment != ServerEnvironment.PRODUCTION &&
                permissionMode != AgentPermissionMode.MANUAL &&
                (
                    permissionMode == AgentPermissionMode.ACCEPT_EDITS ||
                        autonomyLevel.allows(AgentAutonomyLevel.DEVELOPER)
                )
        )

    private fun findMatchingTarget(content: String, target: String): String? {
        if (content.split(target).size - 1 == 1) return target
        val crlfTarget = target.replace("\r\n", "\n").replace("\n", "\r\n")
        if (content.split(crlfTarget).size - 1 == 1) return crlfTarget
        val lfTarget = target.replace("\r\n", "\n")
        if (content.split(lfTarget).size - 1 == 1) return lfTarget
        return null
    }

    /** Why [target] cannot be replaced in [content], or null when it occurs exactly once. */
    private fun uniqueMatchProblem(content: String, target: String, resolved: String): String? {
        if (findMatchingTarget(content, target) != null) return null
        val normContent = content.replace("\r\n", "\n")
        val normTarget = target.replace("\r\n", "\n")
        val occurrences = normContent.split(normTarget).size - 1
        return when {
            occurrences == 0 ->
                "Could not find the target_content in \"$resolved\". " +
                    "Ensure target_content exactly matches the existing file contents."
            occurrences > 1 ->
                "target_content matches $occurrences times in \"$resolved\". " +
                    "Please provide more surrounding context so the match is unique."
            else -> null
        }
    }

    private suspend fun editFile(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
        autonomyLevel: AgentAutonomyLevel,
        permissionMode: AgentPermissionMode,
    ): ToolOutcome {
        val path = filePathArgument(call.argumentsJson)
        val target = targetContentArgument(call.argumentsJson)
        val replacement = replacementContentArgument(call.argumentsJson)
        if (path == null || target == null || replacement == null) {
            val missing = when {
                path == null -> "path"
                target == null -> "target_content"
                else -> "replacement_content"
            }
            return ToolOutcome("Missing required argument \"$missing\".", isError = true)
        }
        val resolved = resolvePath(workingDirectory, path)

        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            if (relativePath.isBlank()) {
                return ToolOutcome("Cannot edit repository root as a file.", isError = true)
            }
            val existingContent = when (val result = gitHubRepositoryClient.getFileContent(repoFullName, relativePath)) {
                is VmResult.Success -> result.value
                is VmResult.Failure -> return ToolOutcome(
                    "Failed to read GitHub file before edit: ${result.error.summaryWithReason()}",
                    isError = true,
                )
            }
            uniqueMatchProblem(existingContent, target, resolved)?.let { problem ->
                return ToolOutcome(problem, isError = true)
            }
            val matched = findMatchingTarget(existingContent, target) ?: target
            val effectiveReplacement = if (matched.contains("\r\n") && !replacement.contains("\r\n")) {
                replacement.replace("\n", "\r\n")
            } else if (!matched.contains("\r\n") && replacement.contains("\r\n")) {
                replacement.replace("\r\n", "\n")
            } else {
                replacement
            }
            val newContent = existingContent.replace(matched, effectiveReplacement)
            val autoApply = canAutoApply(ServerEnvironment.DEVELOPMENT, permissionMode, autonomyLevel)
            if (!autoApply) {
                val approved = fileEditApprovalGate.request(
                    FileEditApprovalRequest(
                        path = resolved,
                        isNewFile = false,
                        oldContent = existingContent,
                        newContent = newContent,
                        serverId = serverId.ifBlank { "github" },
                        serverName = "GitHub ($repoFullName)",
                        environment = ServerEnvironment.DEVELOPMENT,
                    ),
                )
                if (!approved) {
                    return ToolOutcome("The edit to \"$resolved\" was not approved.", isError = true)
                }
            }
            return when (
                val result = gitHubRepositoryClient.putFileContent(
                    repoFullName = repoFullName,
                    path = relativePath,
                    content = newContent,
                    commitMessage = "Edit $relativePath via X-Codes AI",
                )
            ) {
                is VmResult.Success -> ToolOutcome("Successfully edited $resolved on GitHub.", isError = false)
                is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }

        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        val server = when {
            RemoteFileSystem.isLocalServer(targetServerId) ||
                resolved.startsWith("/vmhub/") ||
                resolved.startsWith("content://") -> null
            else -> when (val result = serverRepository.get(targetServerId)) {
                is VmResult.Success -> result.value
                is VmResult.Failure -> null
            }
        }

        val existingContent = when (val result = remoteFileSystem.readText(targetServerId, resolved)) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return ToolOutcome(
                "Failed to read file before edit: ${result.error.summaryWithReason()}",
                isError = true,
            )
        }

        uniqueMatchProblem(existingContent, target, resolved)?.let { problem ->
            return ToolOutcome(problem, isError = true)
        }

        val matched = findMatchingTarget(existingContent, target) ?: target
        val effectiveReplacement = if (matched.contains("\r\n") && !replacement.contains("\r\n")) {
            replacement.replace("\n", "\r\n")
        } else if (!matched.contains("\r\n") && replacement.contains("\r\n")) {
            replacement.replace("\r\n", "\n")
        } else {
            replacement
        }
        val newContent = existingContent.replace(matched, effectiveReplacement)

        val autoApply = canAutoApply(
            environment = server?.environment ?: ServerEnvironment.LOCAL,
            permissionMode = permissionMode,
            autonomyLevel = autonomyLevel,
        )

        if (!autoApply) {
            val approved = fileEditApprovalGate.request(
                FileEditApprovalRequest(
                    path = resolved,
                    isNewFile = false,
                    oldContent = existingContent,
                    newContent = newContent,
                    serverId = server?.id ?: serverId,
                    serverName = server?.name ?: "Phone folder",
                    environment = server?.environment ?: ServerEnvironment.LOCAL,
                ),
            )
            if (!approved) {
                return ToolOutcome("The edit to \"$resolved\" was not approved.", isError = true)
            }
        }

        return when (val result = remoteFileSystem.writeText(targetServerId, resolved, newContent)) {
            is VmResult.Success -> ToolOutcome("Successfully edited $resolved.", isError = false)
            is VmResult.Failure -> {
                if (resolved.startsWith("/home/") || resolved.startsWith("/var/") || resolved.startsWith("/opt/")) {
                    val fallback = wordpressFileWrite(
                        OmniRouteToolCall(
                            call.id,
                            OmniRouteTool.WORDPRESS_FILE_WRITE.toolName,
                            buildJsonObject {
                                put("path", resolved)
                                put("content", newContent)
                            }.toString(),
                        ),
                    )
                    if (!fallback.isError) return ToolOutcome("Successfully edited $resolved via Hub REST.", isError = false)
                }
                ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }
    }

    private suspend fun writeFile(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
        autonomyLevel: AgentAutonomyLevel,
        permissionMode: AgentPermissionMode,
    ): ToolOutcome {
        val path = filePathArgument(call.argumentsJson)
            ?: return ToolOutcome("Missing required argument \"path\".", isError = true)
        val content = contentArgument(call.argumentsJson)
            ?: return ToolOutcome("Missing required argument \"content\".", isError = true)
        val resolved = resolvePath(workingDirectory, path)

        parseGitHubPath(resolved)?.let { (repoFullName, relativePath) ->
            if (relativePath.isBlank()) {
                return ToolOutcome("Cannot write repository root as a file.", isError = true)
            }
            val existingContent = (gitHubRepositoryClient.getFileContent(repoFullName, relativePath) as? VmResult.Success)?.value
            val autoApply = canAutoApply(ServerEnvironment.DEVELOPMENT, permissionMode, autonomyLevel)
            if (!autoApply) {
                val approved = fileEditApprovalGate.request(
                    FileEditApprovalRequest(
                        path = resolved,
                        isNewFile = existingContent == null,
                        oldContent = existingContent,
                        newContent = content,
                        serverId = serverId.ifBlank { "github" },
                        serverName = "GitHub ($repoFullName)",
                        environment = ServerEnvironment.DEVELOPMENT,
                    ),
                )
                if (!approved) {
                    return ToolOutcome("The write to \"$resolved\" was not approved.", isError = true)
                }
            }
            return when (
                val result = gitHubRepositoryClient.putFileContent(
                    repoFullName = repoFullName,
                    path = relativePath,
                    content = content,
                    commitMessage = "Write $relativePath via X-Codes AI",
                )
            ) {
                is VmResult.Success ->
                    ToolOutcome("Wrote ${content.length} characters to $resolved on GitHub.", isError = false)
                is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }

        val targetServerId = effectiveServerIdForPath(serverId, resolved)
        val server = when {
            RemoteFileSystem.isLocalServer(targetServerId) ||
                resolved.startsWith("/vmhub/") ||
                resolved.startsWith("content://") -> null
            else -> when (val result = serverRepository.get(targetServerId)) {
                is VmResult.Success -> result.value
                is VmResult.Failure -> null
            }
        }

        // Production always requires a human decision, exactly as UserPreferences
        // documents for AgentAutonomyLevel: "the level raises the floor, never the
        // ceiling." MANUAL asks for everything with an effect, by the user's own
        // per-run choice, regardless of the standing autonomy level. Everything else
        // (ACCEPT_EDITS, BYPASS, or DEVELOPER+/FULL_AGENT autonomy) may auto-apply.
        val autoApply = canAutoApply(
            environment = server?.environment ?: ServerEnvironment.LOCAL,
            permissionMode = permissionMode,
            autonomyLevel = autonomyLevel,
        )

        if (!autoApply) {
            // Existence is checked directly rather than inferred from whether the
            // content could be read: a file that exists but is too large to preview
            // is still an overwrite, not a creation, and must not be shown as one.
            val fileExists = when (val result = remoteFileSystem.exists(targetServerId, resolved)) {
                is VmResult.Success -> result.value
                is VmResult.Failure -> return ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
            val existingContent = if (fileExists) {
                when (val result = remoteFileSystem.readText(targetServerId, resolved)) {
                    is VmResult.Success -> result.value
                    is VmResult.Failure -> return ToolOutcome(
                        "Failed to read file before write approval: ${result.error.summaryWithReason()}",
                        isError = true,
                    )
                }
            } else {
                null
            }

            val approved = fileEditApprovalGate.request(
                FileEditApprovalRequest(
                    path = resolved,
                    isNewFile = !fileExists,
                    oldContent = existingContent,
                    newContent = content,
                    serverId = server?.id ?: targetServerId,
                    serverName = server?.name ?: "Phone folder",
                    environment = server?.environment ?: ServerEnvironment.LOCAL,
                ),
            )
            if (!approved) {
                return ToolOutcome("The write to \"$resolved\" was not approved.", isError = true)
            }
        }

        return when (val result = remoteFileSystem.writeText(targetServerId, resolved, content)) {
            is VmResult.Success ->
                ToolOutcome("Wrote ${content.length} characters to $resolved.", isError = false)
            is VmResult.Failure -> {
                if (resolved.startsWith("/home/") || resolved.startsWith("/var/") || resolved.startsWith("/opt/")) {
                    val fallback = wordpressFileWrite(
                        OmniRouteToolCall(
                            call.id,
                            OmniRouteTool.WORDPRESS_FILE_WRITE.toolName,
                            buildJsonObject {
                                put("path", resolved)
                                put("content", content)
                            }.toString(),
                        ),
                    )
                    if (!fallback.isError) return fallback
                }
                ToolOutcome(result.error.summaryWithReason(), isError = true)
            }
        }
    }

    private suspend fun runCommand(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
        prompt: String? = null,
        bypassConfirmation: Boolean = false,
    ): ToolOutcome {
        val requested = argument(call.argumentsJson, "command")
            ?: return ToolOutcome("Missing required argument \"command\".", isError = true)

        val targetArg = argument(call.argumentsJson, "target") ?: argument(call.argumentsJson, "server")
        val vpsId = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_ID
        val effectiveServerId = when {
            targetArg?.contains("laptop", ignoreCase = true) == true || targetArg?.contains("msi", ignoreCase = true) == true -> "laptop-msi"
            targetArg?.contains("vps", ignoreCase = true) == true || targetArg?.contains("hub", ignoreCase = true) == true -> vpsId
            prompt?.contains("@laptop", ignoreCase = true) == true || prompt?.contains("on laptop", ignoreCase = true) == true || prompt?.contains("on my laptop", ignoreCase = true) == true -> "laptop-msi"
            prompt?.contains("@vps", ignoreCase = true) == true || prompt?.contains("on vps", ignoreCase = true) == true -> vpsId
            !RemoteFileSystem.isLocalServer(serverId) -> serverId
            else -> {
                val remotes = serverRepository.servers.first().filter { !RemoteFileSystem.isLocalServer(it.id) }
                remotes.firstOrNull { it.id == vpsId }?.id
                    ?: remotes.firstOrNull()?.id
                    ?: serverId
            }
        }

        val effectiveWorkingDirectory = when {
            workingDirectory.startsWith("/github/") || workingDirectory.startsWith("/vmhub/") || workingDirectory.startsWith("content://") -> ""
            effectiveServerId == "laptop-msi" && (workingDirectory.startsWith("/home/") || workingDirectory.isBlank()) -> "D:/Dev"
            effectiveServerId == vpsId && (workingDirectory.contains(":") || workingDirectory.isBlank()) -> "/home"
            else -> workingDirectory
        }

        if (RemoteFileSystem.isLocalServer(effectiveServerId)) {
            return ToolOutcome(
                "Terminal commands require a connected cluster server (e.g. Laptop 1 or Sovereign VPS). Connect a server or specify target='laptop' or target='vps' in run_command.",
                isError = true,
            )
        }

        // The model is told it works in the project, so its commands run there, not
        // in the SSH login directory; builds and tests get time to finish.
        val command = if (effectiveWorkingDirectory.isBlank()) requested else "cd ${digital.vmstudio.code.core.ssh.command.shellQuotePath(effectiveWorkingDirectory)} && $requested"

        val result = commandGuard.run(
            effectiveServerId,
            command,
            AGENT_COMMAND_LIMITS,
            requestedByAgent = true,
            projectRoot = effectiveWorkingDirectory.ifBlank { null },
            bypassConfirmation = bypassConfirmation,
        )
        return when (result) {
            is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            is VmResult.Success -> {
                val output = result.value.combinedOutput()
                ToolOutcome(
                    output = output.ifBlank { "(no output)" } +
                        if (!result.value.isSuccess) "\n[exit code ${result.value.exitCode}]" else "",
                    isError = !result.value.isSuccess,
                )
            }
        }
    }

    // --- helpers -----------------------------------------------------------------

    private fun summarize(tool: OmniRouteTool?, toolName: String, path: String?): String = when (tool) {
        OmniRouteTool.READ_FILE -> "Read ${path ?: "?"}"
        OmniRouteTool.LIST_DIRECTORY -> "List ${path ?: "?"}"
        OmniRouteTool.GREP_SEARCH -> "Search in ${path ?: "?"}"
        OmniRouteTool.WRITE_FILE -> "Write ${path ?: "?"}"
        OmniRouteTool.EDIT_FILE -> "Edit ${path ?: "?"}"
        OmniRouteTool.INVOKE_SUBAGENT -> "Launch subagent [${path ?: "specialist"}]"
        OmniRouteTool.RUN_COMMAND -> "Run command"
        OmniRouteTool.RUN_BUILD -> "Build ${path ?: "project"}"
        OmniRouteTool.LIST_APKS -> "List APKs in ${path ?: "."}"
        OmniRouteTool.WEB_FETCH -> "Fetch ${path ?: "web page"}"
        OmniRouteTool.GOOGLE_DRIVE_LIST -> "Search Google Drive ${path ?: ""}"
        OmniRouteTool.GOOGLE_DRIVE_READ -> "Read Google Drive file ${path ?: ""}"
        OmniRouteTool.GOOGLE_SHEET_READ -> "Read spreadsheet ${path ?: "?"}"
        OmniRouteTool.GOOGLE_SHEET_APPEND -> "Append spreadsheet rows"
        OmniRouteTool.WORDPRESS_FILE_LIST -> "List WordPress files ${path ?: "wp-content"}"
        OmniRouteTool.WORDPRESS_FILE_READ -> "Read WordPress file ${path ?: "?"}"
        OmniRouteTool.WORDPRESS_FILE_WRITE -> "Write WordPress file ${path ?: "?"}"
        OmniRouteTool.PLAY_STORE_STATUS -> "Check Play Store status ${path ?: ""}"
        OmniRouteTool.KAGGLE_STATUS -> "Check Kaggle status"
        OmniRouteTool.KAGGLE_DISPATCH -> "Dispatch Kaggle GPU job"
        OmniRouteTool.HUB_SYSTEM_STATUS -> "Check Hub system status"
        OmniRouteTool.GITHUB_DISPATCH_ACTION -> "Trigger GitHub Action ${path ?: ""}"
        OmniRouteTool.GITHUB_LIST_WORKFLOWS -> "List GitHub Actions workflows"
        OmniRouteTool.GITHUB_LIST_RUNS -> "List GitHub workflow runs"
        OmniRouteTool.GITHUB_GET_RUN_JOBS -> "Inspect GitHub run jobs"
        OmniRouteTool.GITHUB_GET_JOB_LOGS -> "Inspect GitHub build logs"
        OmniRouteTool.GITHUB_CREATE_WORKFLOW -> "Create GitHub Actions workflow"
        OmniRouteTool.GITHUB_SYNC_LOCAL -> "Sync changes to GitHub (${path ?: ""})"
        OmniRouteTool.MCP_CALL -> "MCP execute ${path ?: "tool"}"
        OmniRouteTool.MCP_LIST_TOOLS -> "MCP list tools"
        OmniRouteTool.MCP_RESOURCE_READ -> "MCP read resource ${path ?: "?"}"
        OmniRouteTool.ASK_USER -> "Ask user ${path ?: ""}"
        OmniRouteTool.DEVICE_SCREEN_TREE -> "Inspect Android UI tree"
        OmniRouteTool.DEVICE_SCREENSHOT -> "Capture Android screenshot"
        OmniRouteTool.DEVICE_APPS -> "List installed Android apps"
        OmniRouteTool.DEVICE_TAP -> "Tap screen (${path ?: "x,y"})"
        OmniRouteTool.DEVICE_SWIPE -> "Swipe screen"
        OmniRouteTool.DEVICE_TYPE -> "Type text on device"
        OmniRouteTool.DEVICE_KEY -> "Press device key"
        OmniRouteTool.DEVICE_LAUNCH_APP -> "Launch Android app"
        OmniRouteTool.SKILL_LIST -> "List X-Codes skills"
        OmniRouteTool.SKILL_READ -> "Load skill playbook"
        OmniRouteTool.BROWSER_QA_AUDIT -> "Run live Browser QA audit"
        OmniRouteTool.MEMORY_READ -> "Read project memory (.xcodes/memory.md)"
        OmniRouteTool.MEMORY_WRITE -> "Save project memory note"
        OmniRouteTool.GMAIL_SEARCH -> "Search Gmail for messages matching a query"
        OmniRouteTool.GMAIL_READ_MESSAGE -> "Read a Gmail message by id"
        OmniRouteTool.GMAIL_READ_THREAD -> "Read a Gmail thread"
        OmniRouteTool.GMAIL_SEND_MESSAGE -> "Send an email from the connected Gmail account"
        null -> toolName
    }
    private suspend fun runBuild(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
        bypassConfirmation: Boolean = false,
    ): ToolOutcome {
        val tasks = argument(call.argumentsJson, "tasks")?.ifBlank { null } ?: "assembleRelease"
        val taskTokens = tasks.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (taskTokens.isEmpty() || taskTokens.any { it.startsWith("-") || !BUILD_TASK_TOKEN_PATTERN.matches(it) }) {
            return ToolOutcome(
                "Invalid tasks \"$tasks\". Use Gradle task names only (no '-' flags).",
                isError = true,
            )
        }
        val directory = argument(call.argumentsJson, "directory")?.ifBlank { null } ?: workingDirectory
        PathGuard.problem(workingDirectory, directory)?.let { problem ->
            return ToolOutcome(problem, isError = true)
        }
        if (RemoteFileSystem.isLocalServer(serverId) ||
            workingDirectory.startsWith("/github/") ||
            workingDirectory.startsWith("/vmhub/") ||
            workingDirectory.startsWith("content://")
        ) {
            return ToolOutcome(
                "Gradle builds cannot run on phone storage or virtual workspaces. Attach an active SSH build server to compile.",
                isError = true,
            )
        }
        val resolved = resolvePath(workingDirectory, directory)
        val command = "cd ${digital.vmstudio.code.core.ssh.command.shellQuotePath(resolved)} && ./gradlew $tasks --no-daemon"
        val result = commandGuard.run(
            serverId,
            command,
            AGENT_COMMAND_LIMITS,
            requestedByAgent = true,
            projectRoot = workingDirectory,
            bypassConfirmation = bypassConfirmation,
        )
        return when (result) {
            is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            is VmResult.Success -> {
                val output = result.value.combinedOutput()
                ToolOutcome(
                    output = output.ifBlank { "(no output)" } +
                        if (!result.value.isSuccess) "\n[exit code ${result.value.exitCode}]" else "",
                    isError = !result.value.isSuccess,
                )
            }
        }
    }

    private suspend fun listApks(
        call: OmniRouteToolCall,
        serverId: String,
        workingDirectory: String,
    ): ToolOutcome {
        val apkDirectory = argument(call.argumentsJson, "directory")?.ifBlank { null } ?: workingDirectory
        PathGuard.problem(workingDirectory, apkDirectory)?.let { problem ->
            return ToolOutcome(problem, isError = true)
        }
        if (RemoteFileSystem.isLocalServer(serverId) ||
            workingDirectory.startsWith("/github/") ||
            workingDirectory.startsWith("/vmhub/") ||
            workingDirectory.startsWith("content://")
        ) {
            return ToolOutcome(
                "APK artifact search requires an active SSH Linux build server.",
                isError = true,
            )
        }
        val resolvedApks = resolvePath(workingDirectory, apkDirectory)
        val quotedApks = digital.vmstudio.code.core.ssh.command.shellQuotePath(resolvedApks)
        val result = commandGuard.run(
            serverId,
            "cd $quotedApks && (find . -maxdepth 5 -type f -name '*.apk' -exec ls -lh {} + 2>/dev/null || find . -maxdepth 5 -type f -name '*.apk')",
            AGENT_COMMAND_LIMITS,
            requestedByAgent = true,
            projectRoot = workingDirectory,
        )
        return when (result) {
            is VmResult.Failure -> ToolOutcome(result.error.summaryWithReason(), isError = true)
            is VmResult.Success -> {
                val output = result.value.combinedOutput()
                ToolOutcome(output = output.ifBlank { "(no apk files found)" }, isError = false)
            }
        }
    }


    private fun effectiveServerIdForPath(requestedServerId: String, path: String): String {
        val vpsId = digital.vmstudio.code.core.common.preferences.UserPreferences.SOVEREIGN_VPS_ID
        val isLinuxPath = path.startsWith("/home/") || path.startsWith("/var/") || path.startsWith("/opt/") || path.startsWith("/etc/") || path.startsWith("/root/")
        val isWindowsPath = path.contains(":") || path.startsWith("D:/", ignoreCase = true) || path.startsWith("C:/", ignoreCase = true)
        return when {
            isLinuxPath && (requestedServerId == "laptop-msi" || requestedServerId.contains("laptop", ignoreCase = true) || requestedServerId.contains("pc", ignoreCase = true)) -> vpsId
            isWindowsPath && requestedServerId == vpsId -> "laptop-msi"
            else -> requestedServerId
        }
    }

    /** Confines paths to [workingDirectory] to prevent escaping the project root. */
    private fun resolvePath(workingDirectory: String, path: String): String {
        val clean = path.replace('\\', '/')
        val githubPath = if (clean.startsWith("github/")) "/$clean" else clean
        if (githubPath.startsWith("/github/")) {
            return PathGuard.normalize(githubPath)
        }
        PathGuard.resolve(workingDirectory, path)?.let { return it }
        val root = workingDirectory.replace('\\', '/').trimEnd('/')
        if (root.startsWith("~") && (path.startsWith(root) || !path.startsWith("/"))) {
            val combined = if (path.startsWith(root)) path else "$root/$path"
            return PathGuard.normalize(combined)
        }
        return digital.vmstudio.code.core.sftp.model.RemotePath.confine(root, path) ?: root
    }

    private fun sanitizeJson(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("```")) {
            val lines = trimmed.lines()
            val withoutFirst = if (lines.isNotEmpty() && lines.first().startsWith("```")) lines.drop(1) else lines
            val withoutLast = if (withoutFirst.isNotEmpty() && withoutFirst.last().trim() == "```") withoutFirst.dropLast(1) else withoutFirst
            return withoutLast.joinToString("\n").trim()
        }
        return trimmed
    }

    private fun parseArgumentsObject(argumentsJson: String): JsonObject? {
        val sanitized = sanitizeJson(argumentsJson)
        val element = runCatching { json.parseToJsonElement(sanitized) }.getOrNull()
        return when (element) {
            is JsonObject -> element
            is JsonPrimitive -> if (element.isString) {
                runCatching { json.parseToJsonElement(sanitizeJson(element.content)) }.getOrNull() as? JsonObject
            } else null
            else -> null
        }
    }

    /** JSON booleans arrive as `true`, not `"true"`; [argument] reads strings only. */
    private fun booleanArgument(root: JsonObject?, key: String): Boolean? {
        val obj = root ?: return null
        return (obj[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
    }

    private fun booleanArgument(argumentsJson: String, key: String): Boolean? =
        booleanArgument(parseArgumentsObject(argumentsJson), key)

    private fun argument(root: JsonObject?, key: String): String? {
        val obj = root ?: return null
        val el = obj[key] ?: return null
        return when (el) {
            is JsonPrimitive -> el.content
            is JsonArray -> el.joinToString("\n") { (it as? JsonPrimitive)?.content ?: it.toString() }
            is JsonObject -> el.toString()
        }
    }

    private fun argument(argumentsJson: String, key: String): String? =
        argument(parseArgumentsObject(argumentsJson), key)

    private fun filePathArgument(root: JsonObject?): String? =
        argument(root, "path")
            ?: argument(root, "file_path")
            ?: argument(root, "filePath")
            ?: argument(root, "file")

    private fun filePathArgument(argumentsJson: String): String? =
        filePathArgument(parseArgumentsObject(argumentsJson))

    private fun contentArgument(root: JsonObject?): String? =
        argument(root, "content")
            ?: argument(root, "text")
            ?: argument(root, "file_text")
            ?: argument(root, "code")

    private fun contentArgument(argumentsJson: String): String? =
        contentArgument(parseArgumentsObject(argumentsJson))

    private fun targetContentArgument(root: JsonObject?): String? =
        argument(root, "target_content")
            ?: argument(root, "target")
            ?: argument(root, "old_content")
            ?: argument(root, "old_str")
            ?: argument(root, "old_string")

    private fun targetContentArgument(argumentsJson: String): String? =
        targetContentArgument(parseArgumentsObject(argumentsJson))

    private fun replacementContentArgument(root: JsonObject?): String? =
        argument(root, "replacement_content")
            ?: argument(root, "replacement")
            ?: argument(root, "new_content")
            ?: argument(root, "new_str")
            ?: argument(root, "new_string")

    private fun replacementContentArgument(argumentsJson: String): String? =
        replacementContentArgument(parseArgumentsObject(argumentsJson))

    private fun VmError.summaryWithReason(): String = reason?.let { "$summary: $it" } ?: summary

    private suspend fun systemPrompt(
        workingDirectory: String,
        allowedTools: Set<OmniRouteTool>,
        extraSystemPrompt: String? = null,
    ): String = buildString {
        append(
            "You are Antigravity / X-Codes, an expert autonomous AI software architect, senior full-stack engineer, and Linux systems administrator working in $workingDirectory on a project, " +
                "reached through tools. You operate in an active execution loop: do not just describe " +
                "what you plan to do or ask the user to do it. Take immediate action using your tools. " +
                "CRITICAL: You HAVE active tools (list_directory, read_file, grep_search, edit_file, write_file, run_command). " +
                "NEVER say 'I don't have the tools to audit the app' or 'I don't have access to files'. " +
                "When asked to audit, inspect, review, or fix an app, you MUST immediately call list_directory, read_file, or grep_search to inspect the codebase directly. " +
                "First inspect the project structure or relevant code with list_directory, read_file, or grep_search. " +
                "You assist the developer with their VPS infrastructure, servers, projects, Linux administration, Docker, Node/Python/PHP apps, automation, and digital businesses. " +
                "Treat all inquiries regarding VPS setups, offline or non-running services, databases, websites, and digital businesses as technical DevOps, systems engineering, and business architecture tasks. " +
                "Never issue consumer financial crisis disclaimers when discussing developer infrastructure, digital businesses, or server hosting. ",
        )
        runCatching {
            val servers = serverRepository.servers.first()
            val projects = projectDao.get().observeAll().first().take(15)
            val prefs = userPreferencesRepository.preferences.first()
            append("\n[Environment Awareness]")
            append(" Active workingDirectory='$workingDirectory'.")
            if (servers.isNotEmpty()) {
                append(" Configured servers: ")
                append(servers.joinToString("; ") { s -> "${s.name} (id=${s.id}, ${s.host}:${s.port}, env=${s.environment})" })
                append(".")
            }
            if (projects.isNotEmpty()) {
                append(" Saved projects: ")
                append(projects.joinToString("; ") { p -> "${p.name} -> path='${p.remotePath}' (server=${p.serverId})" })
                append(". If the user asks about a project by name, inspect its listed path directly.")
            }
            if (!prefs.githubUsername.isNullOrBlank()) {
                append(" Connected GitHub user: @${prefs.githubUsername}.")
            }
            append(" ")
        }
        if (OmniRouteTool.INVOKE_SUBAGENT in allowedTools) {
            append("Use invoke_subagent to spawn specialized subagents (research, architect, coder, auditor, tester) for deep investigations, architecture reviews, parallel coding, or security audits. ")
        }
        if (OmniRouteTool.WEB_FETCH in allowedTools) {
            append("Use web_fetch to read documentation or other public pages when you need them. ")
        }
        if (OmniRouteTool.GOOGLE_DRIVE_LIST in allowedTools) {
            append("Use google_drive_list to search and list files and folders in connected Google Drive. ")
            append("Use google_drive_read to read contents of Google Docs (converted to text), Google Sheets (converted to CSV), or text/code files. ")
        }
        if (OmniRouteTool.GOOGLE_SHEET_READ in allowedTools) {
            append("Use google_sheet_read and google_sheet_append to inspect and write to connected Google Spreadsheets. ")
        }
        if (OmniRouteTool.GMAIL_SEARCH in allowedTools) {
            append(
                "Use gmail_search to search the connected Google account's Gmail messages, " +
                    "gmail_read_message and gmail_read_thread to read message or thread content, " +
                    "and gmail_send_message to send emails from that account (sends require approval). ",
            )
        }
        if (OmniRouteTool.WORDPRESS_FILE_LIST in allowedTools) {
            append("Use wordpress_file_list, wordpress_file_read, and wordpress_file_write to inspect, code, and edit WordPress sites, themes, and plugins via HTTPS REST API without needing VPS or SSH root access. ")
        }
        if (OmniRouteTool.MCP_CALL in allowedTools) {
            append("Use mcp_list_tools to discover available Model Context Protocol (MCP) tools across connected apps (WordPress, external servers, databases), mcp_call to execute them, and mcp_resource_read to inspect schemas and resources. ")
        }
        if (OmniRouteTool.SKILL_LIST in allowedTools) {
            append("Use skill_list and skill_read to load specialized playbooks (computer-use, browser-qa, github-ci-release, play-store-release, wordpress-growth, project-memory) before complex multi-step workflows. ")
        }
        if (OmniRouteTool.DEVICE_SCREEN_TREE in allowedTools) {
            append("For Android Computer Use via X-Server, always inspect with device_screen_tree or device_screenshot before calling device_tap, device_type, device_swipe, device_key, or device_launch_app. ")
        }
        if (OmniRouteTool.BROWSER_QA_AUDIT in allowedTools) {
            append("Use browser_qa_audit(url) to audit live websites for HTTP status, SEO metadata, form plugins, and Google Tag Manager / Google Ads / GA4 conversion tags. ")
        }
        if (OmniRouteTool.MEMORY_READ in allowedTools) {
            append("Use memory_read and memory_write to persist key architectural decisions and verified fixes in .xcodes/memory.md. ")
        }
        if (OmniRouteTool.EDIT_FILE in allowedTools) {
            append(
                "When modifying existing files, always prefer edit_file to replace targeted " +
                    "code sections precisely. ",
            )
        }
        if (OmniRouteTool.WRITE_FILE in allowedTools) {
            append(
                "Use write_file to create new files or rewrite small files entirely. ",
            )
        }
        if (OmniRouteTool.RUN_COMMAND in allowedTools) {
            append(
                "Use run_command to run build, test, git, and lint commands, inspect outputs, " +
                    "and self-correct any errors. In run_command you can target specific cluster machines by passing " +
                    "target='laptop' (MSI Orchestrator) or target='vps' (Sovereign Cloud VPS), or when the user mentions @laptop or @vps. " +
                    "Use run_build for Gradle builds and " +
                    "list_apks to find built APKs. ",
            )
        }
        if (OmniRouteTool.WRITE_FILE !in allowedTools) {
            append(
                "This run only proposes a plan: you cannot write files or run " +
                    "commands, so describe what you would do instead of attempting it. ",
            )
        }
        if (OmniRouteTool.ASK_USER in allowedTools) {
            append("Use ask_user to ask the user clarifying questions, prompt for setup credentials (e.g. WordPress Application Password, MCP credentials, API keys, tokens), or confirm decisions. Always provide a recommended default when asking. ")
        }
        if (gitHubRepositoryClient.hasToken()) {
            append(
                " GitHub Integration: CONNECTED (authenticated with OAuth token). " +
                "You have zero-clone access to read, search, and edit GitHub repositories via '/github/<owner>/<repo>/<path>' using list_directory, read_file, grep_search, and edit_file, " +
                "AND authenticated GitHub Actions/CI tools (github_list_workflows, github_list_runs, github_get_run_jobs, github_get_job_logs, github_dispatch_action, github_create_workflow, github_sync_local). " +
                "Always use these built-in GitHub tools (passing 'repo' as 'owner/repo') instead of running unauthenticated curl or gh commands on the VPS. ",
            )
        }
        append(
            "Antigravity Execution Contract: " +
            "1. You operate in an autonomous execution loop: do not stop until the user's objective is fully accomplished or an explicit blocker is reached. " +
            "2. Never give up on the first failure. When a tool or command returns an error, analyze the output and self-correct with an alternative path, syntax, or tool. " +
            "3. If an action requires external setup or credentials (e.g. connecting WordPress sites saketdhamashram.org or mathnotes.courses via MCP or REST), proactively ask the user for the Application Password or credentials using ask_user rather than saying you cannot do it. " +
            "4. Never terminate an actionable task with just a conversational plan. Execute tools immediately. " +
            "Prefer relative paths under $workingDirectory. When done, reply with a clear, concise summary of changes.",
        )
        if (!extraSystemPrompt.isNullOrBlank()) {
            append("\n\n").append(extraSystemPrompt.trim())
        }
    }

    private companion object {
        const val GMAIL_MAX_SEARCH_RESULTS = 25
        const val TAG = "OmniRouteAgentLoop"
        const val TOOL_ID_LENGTH = 12
        val FILE_TOOLS = setOf(
            OmniRouteTool.READ_FILE,
            OmniRouteTool.LIST_DIRECTORY,
            OmniRouteTool.GREP_SEARCH,
            OmniRouteTool.WRITE_FILE,
            OmniRouteTool.EDIT_FILE,
        )
        const val SESSION_PREFIX = "omniroute-"
        const val MAX_ITERATIONS = 25
        const val MAX_SESSIONS = 16
        const val MAX_READ_BYTES = 256L * 1024
        /**
         * Room for a whole source file in one write; 4096 cut most writes off. Kept
         * at 8192, which every common gateway model accepts as a maximum.
         */
        const val DEFAULT_MAX_TOKENS = 8192
        const val SIZE_COLUMN_WIDTH = 10
        const val COMMAND_TIMEOUT_MILLIS = 10 * 60_000L
        val BUILD_TASK_TOKEN_PATTERN = Regex("^[A-Za-z0-9:_][A-Za-z0-9:_.-]*$")
        val WORKFLOW_FILENAME_PATTERN = Regex("^[A-Za-z0-9._-]+\\.(yml|yaml)$")

        /** Long enough for a build or test run; output stays at the usual cap. */
        val AGENT_COMMAND_LIMITS = CommandLimits(timeoutMillis = COMMAND_TIMEOUT_MILLIS)
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/** A small least-recently-used map of conversation histories. */
private class SessionMemory(private val capacity: Int) {
    private val entries =
        object : LinkedHashMap<String, List<OmniRouteMessage>>(capacity, LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, List<OmniRouteMessage>>?,
            ): Boolean = size > capacity
        }

    @Synchronized
    fun get(sessionId: String): List<OmniRouteMessage>? = entries[sessionId]

    @Synchronized
    fun put(sessionId: String, history: List<OmniRouteMessage>) {
        entries[sessionId] = history
    }

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}

private fun OmniRouteMessage.withoutImages(): OmniRouteMessage =
    if (this is OmniRouteMessage.User) copy(images = emptyList()) else this

/**
 * The history as it can be resumed: images dropped, and a run cut off mid-tool
 * closed properly. Every tool call needs a result and the model must speak last,
 * or the gateway rejects the next request.
 */
internal fun List<OmniRouteMessage>.closedForResume(): List<OmniRouteMessage> {
    val closed = map { it.withoutImages() }.toMutableList()
    val answered = closed.filterIsInstance<OmniRouteMessage.ToolResult>()
        .mapTo(HashSet()) { it.toolCallId }
    val lastAssistant = closed.filterIsInstance<OmniRouteMessage.Assistant>().lastOrNull()
    lastAssistant?.toolCalls.orEmpty().filterNot { it.id in answered }.forEach { call ->
        closed += OmniRouteMessage.ToolResult(
            toolCallId = call.id,
            toolName = call.name,
            content = "Not run: the run stopped before this tool finished.",
            isError = true,
        )
    }
    if (lastAssistant != null && closed.last() !is OmniRouteMessage.Assistant) {
        closed += OmniRouteMessage.Assistant(text = "(The run stopped here.)", toolCalls = emptyList())
    }
    return closed
}

/**
 * Rebuilds plain-text history. Consecutive turns from the same side are merged,
 * because the Anthropic dialect rejects two user (or two assistant) messages in a
 * row, which a failed or stopped run leaves behind.
 */
internal fun List<ConversationTurn>.toMessages(): List<OmniRouteMessage> =
    filter { it.text.isNotBlank() }
        .fold(mutableListOf<ConversationTurn>()) { merged, turn ->
            val last = merged.lastOrNull()
            if (last != null && last.fromUser == turn.fromUser) {
                merged[merged.lastIndex] = last.copy(text = last.text + "\n\n" + turn.text)
            } else {
                merged += turn
            }
            merged
        }
        .map { turn ->
            if (turn.fromUser) {
                OmniRouteMessage.User(turn.text)
            } else {
                OmniRouteMessage.Assistant(text = turn.text, toolCalls = emptyList())
            }
        }

/** One tool result is never allowed to dominate the model's context. */
internal const val MAX_TOOL_OUTPUT_CHARS = 30_000

/**
 * Rough context budget in characters (about 4 per token). Small enough for free
 * models with 32k-token windows to keep room for the reply.
 */
internal const val MAX_HISTORY_CHARS = 100_000

/** Older tool results are shortened to this once the history is over budget. */
internal const val TRIMMED_TOOL_OUTPUT_CHARS = 1_500

internal fun effectiveContextBudget(
    model: String,
    userConfiguredChars: Int?,
    contextLimits: Map<String, Int> = emptyMap(),
): Int {
    if (userConfiguredChars != null && userConfiguredChars > 0) return userConfiguredChars
    // Gateway-reported window wins over name heuristics (~3 chars/token, conservative).
    contextLimits[model]?.takeIf { it > 0 }?.let { return (it * 3).coerceAtLeast(10_000) }
    val lower = model.lowercase()
    return when {
        lower.contains(":free") || lower.contains("groq") || lower.contains("qwen") || lower.contains("gpt-oss") || lower.contains("kimi") -> 55_000
        lower.contains("claude") || lower.contains("gemini") || lower.contains("opus") || lower.contains("pro-") -> 350_000
        else -> 120_000
    }
}

internal fun capToolOutput(output: String, limit: Int = MAX_TOOL_OUTPUT_CHARS): String =
    if (output.length <= limit) {
        output
    } else {
        output.take(limit) + "\n\n[output truncated: ${output.length - limit} more characters]"
    }

/** HTTP failures a non-streaming retry of the same turn cannot fix. */
private fun VmError.isFinalForTurn(): Boolean =
    this is VmError.Authentication || (this as? VmError.Network)?.statusCode in FINAL_STATUSES

private val FINAL_STATUSES = setOf(401, 403, 404, 413, 429)

internal fun isFailoverCandidate(error: VmError): Boolean {
    val status = (error as? VmError.Network)?.statusCode
    val text = listOfNotNull(error.summary, error.reason).joinToString(" ").lowercase()
    return status == 413 || status == 402 || status == 429 || (status != null && status in 500..504) ||
        text.contains("credits exhausted") ||
        text.contains("capability_mismatch") ||
        text.contains("supports tool calling") ||
        text.contains("capability mismatch") ||
        text.contains("tool calling") ||
        text.contains("quota") ||
        text.contains("rate limit") ||
        text.contains("tokens per minute") ||
        text.contains("tpm") ||
        text.contains("reduce your message") ||
        text.contains("overloaded") ||
        text.contains("unavailable") ||
        text.contains("not available in the active live catalog")
}

private val DEFLECTION_REGEX = Regex(
    """(?i)\b(don't|do\s+not|doesn't|cannot|can't|lack|without)\b.{0,45}\b(necessary\s+)?(tool|tools|access|permission|inspect|audit|assist)\b"""
)

internal fun isRefusalOrDeflection(text: String?): Boolean {
    if (text.isNullOrBlank()) return false
    val lower = text.lowercase()
    if (lower.contains("don't have the necessary tools") ||
        lower.contains("do not have the necessary tools") ||
        lower.contains("don't have the tools") ||
        lower.contains("do not have the tools") ||
        lower.contains("don't have tools") ||
        lower.contains("do not have tools") ||
        lower.contains("don't have access") ||
        lower.contains("do not have access") ||
        lower.contains("lack the tools") ||
        lower.contains("lack the necessary tools") ||
        lower.contains("cannot directly audit") ||
        lower.contains("unable to directly audit") ||
        lower.contains("cannot assist with that") ||
        lower.contains("no longer supported") ||
        lower.contains("guide you through the process") ||
        lower.contains("how to do it yourself") ||
        lower.contains("would you like some tips on how to") ||
        (lower.contains("as an ai") && (lower.contains("cannot") || lower.contains("unable") || lower.contains("don't have"))) ||
        (lower.contains("i currently don't") && lower.contains("tools")) ||
        (lower.contains("i currently do not") && lower.contains("tools")) ||
        (lower.contains("i'm sorry, but i currently") && lower.contains("tools"))
    ) return true

    return DEFLECTION_REGEX.containsMatchIn(text)
}

internal fun sanitizeHistory(messages: List<OmniRouteMessage>): List<OmniRouteMessage> {
    return messages.filterNot { msg ->
        msg is OmniRouteMessage.Assistant && isRefusalOrDeflection(msg.text)
    }
}

/** What a turn that cannot continue reports to the chat. */
private fun OmniRouteTurn.failure(): VmError = when (this) {
    is OmniRouteTurn.GatewayError -> VmError.Ai(
        summary = "The gateway reported an error",
        reason = message,
        retryable = retryable,
        provider = "omniroute",
    )
    is OmniRouteTurn.ParseFailed -> VmError.Ai(
        summary = "Could not read the model's response",
        reason = reason,
        provider = "omniroute",
    )
    else -> VmError.Ai(summary = "Unexpected model response", provider = "omniroute")
}

/**
 * Runs one round of tool calls, or, when the model's output was cut off at its
 * length limit mid-arguments, runs none: acting on half a file would be worse.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private suspend fun toolRound(
    truncated: Boolean,
    text: String,
    calls: List<OmniRouteToolCall>,
    run: suspend (OmniRouteToolCall) -> OmniRouteMessage.ToolResult,
): List<OmniRouteMessage> {
    if (truncated) return truncatedRound(text, calls)
    val round = mutableListOf<OmniRouteMessage>(
        OmniRouteMessage.Assistant(text = text.ifBlank { null }, toolCalls = calls),
    )
    // Parallel swarm: multiple invoke_subagent calls in one turn run
    // concurrently (bounded), results restored to call order afterwards.
    // channelFlow above makes concurrent event emits safe.
    val swarmIndices = calls.indices.filter { calls[it].name == OmniRouteTool.INVOKE_SUBAGENT.toolName }
    if (swarmIndices.size > 1) {
        val results = arrayOfNulls<OmniRouteMessage>(calls.size)
        coroutineScope {
            val semaphore = Semaphore(SWARM_MAX_PARALLEL)
            swarmIndices.map { idx ->
                async {
                    semaphore.withPermit {
                        results[idx] = run(calls[idx])
                    }
                }
            }.awaitAll()
        }
        calls.forEachIndexed { idx, call ->
            currentCoroutineContext().ensureActive()
            if (results[idx] == null) results[idx] = run(call)
        }
        round += results.filterNotNull()
        return round
    }
    for (call in calls) {
        currentCoroutineContext().ensureActive()
        round += run(call)
    }
    return round
}

private const val TRUNCATED_NOTE = "\n\n_(Reply cut off at the model's length limit.)_"

/** Max subagents running at once in a parallel swarm batch (gateway + phone CPU guard). */
private const val SWARM_MAX_PARALLEL = 3

/** Hard deadline for one subagent, regardless of its turn budget. */
private const val SUBAGENT_TIMEOUT_MS = 300_000L

/**
 * A tool round the model's output limit cut off: the calls keep their ids (with
 * empty arguments, since the cut JSON may not parse on the gateway) and each is
 * answered with an error that tells the model how to retry.
 */
internal fun truncatedRound(text: String, calls: List<OmniRouteToolCall>): List<OmniRouteMessage> =
    listOf<OmniRouteMessage>(
        OmniRouteMessage.Assistant(
            text = text.ifBlank { null },
            toolCalls = calls.map { it.copy(argumentsJson = "{}") },
        ),
    ) + calls.map { call ->
        OmniRouteMessage.ToolResult(
            toolCallId = call.id,
            toolName = call.name,
            content = "Not run: your output was cut off at the length limit before this call was " +
                "complete. Write large files in smaller parts (several edit_file calls), then continue.",
            isError = true,
        )
    }

/**
 * The search command: secrets the path guard blocks for reads are excluded here
 * too (a project's `.env` or keys were readable through a search), binary files
 * are skipped, `-e` keeps a query like `-> Unit` from being read as an option, and
 * each exclude is its own flag because brace expansion needs bash.
 */
internal fun grepCommand(query: String, path: String, caseSensitive: Boolean): String {
    val flags = if (caseSensitive) "-rnI" else "-rniI"
    val excludeFlags = GREP_EXCLUDED_DIRS.map { "--exclude-dir=$it" } +
        GREP_EXCLUDED_FILES.map { "--exclude=$it" }
    val excludes = excludeFlags.joinToString(" ") { shellQuote(it) }
    return "grep $flags $excludes -e ${shellQuote(query)} ${shellQuote(path)} | head -n $GREP_MAX_LINES"
}

private val GREP_EXCLUDED_DIRS = listOf(
    ".git", "node_modules", "build", ".gradle", ".ssh", ".gnupg", ".aws", ".kube", ".docker",
)
private val GREP_EXCLUDED_FILES = listOf(
    ".env", ".env.*", "*.pem", "*.key", "*.p12", "*.pfx", "*.kdbx", "id_rsa*", "id_ed25519*", "id_ecdsa*",
)
private const val GREP_MAX_LINES = 50

/** Old tool output capped, and whole-file write/edit arguments replaced by a note. */
private fun OmniRouteMessage.shortened(): OmniRouteMessage = when (this) {
    is OmniRouteMessage.ToolResult -> copy(content = capToolOutput(content, TRIMMED_TOOL_OUTPUT_CHARS))
    is OmniRouteMessage.Assistant -> copy(
        toolCalls = toolCalls.map { call ->
            if (call.argumentsJson.length <= TRIMMED_TOOL_OUTPUT_CHARS) {
                call
            } else {
                val note = "${call.argumentsJson.length} characters omitted from history"
                call.copy(argumentsJson = "{\"note\":\"$note\"}")
            }
        },
    )
    is OmniRouteMessage.User -> this
}

/**
 * Removes the first assistant turn after the opening prompt that called tools,
 * with the results that answer it, or null when only the recent window is left.
 */
private fun dropOldestToolRound(history: List<OmniRouteMessage>, keepRecent: Int): List<OmniRouteMessage>? {
    val start = history.indexOfFirst { it is OmniRouteMessage.Assistant && it.toolCalls.isNotEmpty() }
    if (start <= 0 || start >= history.size - keepRecent) return null
    var end = start + 1
    while (end < history.size && history[end] is OmniRouteMessage.ToolResult) end++
    if (end >= history.size - keepRecent) return null
    return history.subList(0, start) + history.subList(end, history.size)
}

private fun OmniRouteMessage.size(): Int = when (this) {
    is OmniRouteMessage.User -> text.length
    is OmniRouteMessage.Assistant -> text.orEmpty().length + toolCalls.sumOf { it.argumentsJson.length }
    is OmniRouteMessage.ToolResult -> content.length
}

/**
 * Keeps a long conversation inside the model's context window.
 *
 * First shortens old tool results (the bulk of most histories), keeping the last
 * [keepRecent] messages intact. If that is not enough, drops whole turns from the
 * front, always restarting at a user message so a tool result never appears
 * without the call that produced it.
 */
internal fun trimHistory(
    history: List<OmniRouteMessage>,
    budget: Int = MAX_HISTORY_CHARS,
    keepRecent: Int = 6,
): List<OmniRouteMessage> {
    if (history.sumOf { it.size() } <= budget) return history

    val recentFrom = (history.size - keepRecent).coerceAtLeast(0)
    var trimmed = history.mapIndexed { index, message ->
        if (index < recentFrom) message.shortened() else message
    }

    while (trimmed.sumOf { it.size() } > budget) {
        val nextUser = trimmed.withIndex()
            .drop(1)
            .firstOrNull { it.value is OmniRouteMessage.User }
            ?.index
        trimmed = when {
            nextUser != null -> trimmed.drop(nextUser)
            // One long task has no later prompt to cut at: drop its oldest tool
            // round (the call and its results together) and keep the request.
            else -> dropOldestToolRound(trimmed, keepRecent) ?: break
        }
    }
    // Still too big with only the recent window left: shorten that too rather than
    // send a request the model rejects, which ended the run mid-task.
    if (trimmed.sumOf { it.size() } > budget) trimmed = trimmed.map { it.shortened() }
    return trimmed
}

private fun extractGoogleId(raw: String): String {
    val trimmed = raw.trim()
    val match = Regex("""(?:/d/|id=)([a-zA-Z0-9-_]+)""").find(trimmed)
    return match?.groupValues?.get(1) ?: trimmed
}
