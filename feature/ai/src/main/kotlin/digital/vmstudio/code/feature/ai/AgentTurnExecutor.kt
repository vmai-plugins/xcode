package digital.vmstudio.code.feature.ai

import android.net.Uri
import digital.vmstudio.code.core.ai.antigravity.AntigravityRemoteBridge
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.ai.model.AgentEvent
import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import digital.vmstudio.code.core.ai.model.AgentRunConfig
import digital.vmstudio.code.core.ai.model.AgentSquadPreset
import digital.vmstudio.code.core.ai.model.ConversationTurn
import digital.vmstudio.code.core.ai.provider.AiProviderRegistry
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.ai.repository.AgentTaskRepository
import digital.vmstudio.code.core.ai.repository.StoredEntry
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.preferences.UserPreferencesSource
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubPaths
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitResult
import digital.vmstudio.code.core.git.GitService
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Immutable specification for one agent turn executed inside [AgentExecutionCoordinator]'s
 * singleton scope, decoupled from any screen ViewModel lifecycle.
 */
data class TurnRequest(
    val conversationId: String,
    val isNewConversation: Boolean,
    val displayPrompt: String,
    val resolvedPrompt: String,
    val serverId: String,
    val workingDirectory: String,
    val selectedModel: String,
    val modelFallbackForRecord: String,
    val permissionMode: AgentPermissionMode,
    val attachmentUriStrings: List<String>,
    val activeAntigravitySessionId: String?,
    val availableProjects: List<Project>,
    val githubRepositories: List<GitHubRepository>,
    val squadPreset: AgentSquadPreset,
)

/**
 * Runs complete conversation creation, attachment staging, mention/rule expansion,
 * Antigravity daemon delegation, and OmniRoute agent execution inside
 * [AgentExecutionCoordinator] so navigating away or switching chats never cancels a turn.
 */
@Singleton
class AgentTurnExecutor @Inject constructor(
    private val executionCoordinator: AgentExecutionCoordinator,
    private val providers: AiProviderRegistry,
    private val conversations: AgentConversationRepository,
    private val tasks: AgentTaskRepository,
    private val attachmentStager: AttachmentStager,
    private val gitService: GitService,
    private val remoteFileSystem: RemoteFileSystem,
    private val githubRepositoryClient: GitHubRepositoryClient,
    private val preferences: UserPreferencesSource,
    private val preferenceStore: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
    private val antigravityRemoteBridge: AntigravityRemoteBridge,
    private val projectHubClient: VmProjectHubClient,
    private val modelCatalog: digital.vmstudio.code.core.ai.omniroute.OmniRouteModelCatalog,
) {
    fun enqueueOrStart(
        queueItemId: String,
        request: TurnRequest,
    ): AgentExecutionCoordinator.EnqueueResult =
        executionCoordinator.enqueueOrStart(
            conversationId = request.conversationId,
            id = queueItemId,
            prompt = request.displayPrompt,
            attachmentCount = request.attachmentUriStrings.size,
        ) { handle ->
            executeTurn(handle, request)
        }

    fun steerNow(
        conversationId: String,
        queuedId: String,
    ): AgentExecutionCoordinator.AttachedRun? =
        executionCoordinator.steerNow(conversationId, queuedId)

    fun removeQueued(conversationId: String, queuedId: String) {
        executionCoordinator.removeQueued(conversationId, queuedId)
    }

    private suspend fun executeTurn(
        handle: AgentExecutionCoordinator.ExecutionHandle,
        request: TurnRequest,
    ) {
        val conversationId = request.conversationId
        val server = request.serverId
        val workDir = request.workingDirectory.trim()
        try {
            if (request.isNewConversation) {
                when (
                    val created = conversations.create(
                        title = chatTitle(request.displayPrompt),
                        providerId = providers.all().first().kind.name,
                        modelId = request.modelFallbackForRecord,
                        serverId = server.ifBlank { null },
                        workingDirectory = workDir.ifBlank { null },
                        id = conversationId,
                    )
                ) {
                    is VmResult.Failure -> {
                        handle.emitEvent(AgentEvent.Failed(created.error))
                        return
                    }
                    is VmResult.Success -> Unit
                }
            }

            if (!request.activeAntigravitySessionId.isNullOrBlank() && server.isNotBlank()) {
                executeAntigravityTurn(handle, request, conversationId, server, request.activeAntigravitySessionId)
                return
            }

            val attachments = request.attachmentUriStrings.map(Uri::parse)
            val staged = if (attachments.isEmpty()) {
                StagedAttachments(emptyList(), emptyList())
            } else {
                when (val result = attachmentStager.stage(server, workDir, attachments)) {
                    is VmResult.Failure -> {
                        handle.emitEvent(AgentEvent.Failed(result.error))
                        return
                    }
                    is VmResult.Success -> result.value.also { files ->
                        val names = files.remotePaths
                            .map { it.substringAfterLast('/') }
                            .ifEmpty { files.displayNames }
                        if (names.isNotEmpty()) {
                            handle.emitEvent(
                                AgentEvent.Diagnostic("Attached: " + names.joinToString(), isStderr = false),
                            )
                        }
                    }
                }
            }

            var resolvedPrompt = request.resolvedPrompt
            if (resolvedPrompt.contains("@git-diff") && server.isNotBlank() && workDir.isNotBlank()) {
                when (val diffRes = gitService.diffAll(server, workDir)) {
                    is GitResult.Success -> {
                        val diffSnippet = diffRes.value.files.joinToString("\n") { file ->
                            "--- ${file.displayPath} (+${file.additions} -${file.deletions})\n" +
                                file.lines.joinToString("\n") { it.text }
                        }.take(10_000)
                        if (diffSnippet.isNotBlank()) {
                            resolvedPrompt = resolvedPrompt.replace("@git-diff", "\n```diff\n$diffSnippet\n```\n")
                        }
                    }
                    is GitResult.Failure -> Unit
                }
            }

            val fileMentions = Regex("""@file:\s*([^\s]+)""")
                .findAll(resolvedPrompt)
                .map { it.groupValues[1] }
                .distinct()
                .toList()
            if (fileMentions.isNotEmpty() && workDir.isNotBlank()) {
                val fileSnippets = mutableListOf<String>()
                val githubInfo = GitHubPaths.parseWorkspacePath(workDir)
                    ?.let { it.repoFullName to it.relativePath }
                for (relPath in fileMentions.take(5)) {
                    val content = when {
                        githubInfo != null -> {
                            val (repo, subDir) = githubInfo
                            val cleanRel = relPath.trimStart('/')
                            val resolvedPath = if (subDir.isNotBlank() && !cleanRel.startsWith(subDir)) "$subDir/$cleanRel" else cleanRel
                            (githubRepositoryClient.getFileContent(repo, resolvedPath) as? VmResult.Success)?.value
                                ?: (githubRepositoryClient.getFileContent(repo, cleanRel) as? VmResult.Success)?.value
                        }
                        server.isNotBlank() -> {
                            val fullPath = if (relPath.startsWith("/")) relPath else "${workDir.trimEnd('/')}/$relPath"
                            (remoteFileSystem.readText(server, fullPath) as? VmResult.Success)?.value
                        }
                        else -> null
                    }
                    if (!content.isNullOrBlank()) {
                        fileSnippets += "--- $relPath ---\n${content.take(24_000)}"
                    }
                }
                if (fileSnippets.isNotEmpty()) {
                    resolvedPrompt += "\n\nReferenced files:\n" + fileSnippets.joinToString("\n\n")
                }
            }

            val mentionMatches = Regex("""@"([^"]+)"|@([a-zA-Z0-9_\-\./]+)""").findAll(resolvedPrompt)
            val candidateTokens = mentionMatches
                .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                .distinct()
                .filterNot { token ->
                    token.startsWith("file:") ||
                        token.equals("git-diff", ignoreCase = true) ||
                        token.equals("terminal", ignoreCase = true)
                }
                .toList()

            val matchedProjects = candidateTokens.mapNotNull { token ->
                request.availableProjects.firstOrNull { project ->
                    project.name.equals(token, ignoreCase = true) ||
                        project.name.replace(" ", "-").equals(token, ignoreCase = true) ||
                        project.id.equals(token, ignoreCase = true)
                }
            }.distinctBy { it.id }

            val matchedRepos = candidateTokens.mapNotNull { token ->
                request.githubRepositories.firstOrNull { repo ->
                    repo.fullName.equals(token, ignoreCase = true) ||
                        repo.fullName.substringAfterLast('/').equals(token, ignoreCase = true)
                } ?: if (token.contains('/') && !token.contains(':') && !token.startsWith("http") && token.count { it == '/' } == 1) {
                    GitHubRepository(
                        id = token.hashCode().toLong(),
                        fullName = token,
                        description = null,
                        defaultBranch = "main",
                        cloneUrl = "https://github.com/$token.git",
                        isPrivate = false,
                    )
                } else null
            }.distinctBy { it.fullName.lowercase() }

            val isSwarmRequested = resolvedPrompt.contains("@swarm", ignoreCase = true)
            val isWebSearchRequested = resolvedPrompt.contains("@web", ignoreCase = true)
            val requestedRoles = buildList {
                if (resolvedPrompt.contains("@architect", ignoreCase = true)) add("Architect (System Design)")
                if (resolvedPrompt.contains("@research", ignoreCase = true) || resolvedPrompt.contains("@explorer", ignoreCase = true)) add("Researcher (Codebase & Symbols)")
                if (resolvedPrompt.contains("@coder", ignoreCase = true) || resolvedPrompt.contains("@developer", ignoreCase = true)) add("Developer (Implementation)")
                if (resolvedPrompt.contains("@security", ignoreCase = true) || resolvedPrompt.contains("@auditor", ignoreCase = true)) add("Auditor (Security & Vulnerabilities)")
                if (resolvedPrompt.contains("@tester", ignoreCase = true) || resolvedPrompt.contains("@qa", ignoreCase = true)) add("Tester (QA & Edge Cases)")
                if (resolvedPrompt.contains("@frontend", ignoreCase = true)) add("Frontend (UI/Web/Compose)")
                if (resolvedPrompt.contains("@backend", ignoreCase = true)) add("Backend (APIs/Databases)")
                if (resolvedPrompt.contains("@reviewer", ignoreCase = true)) add("Reviewer (Diff Audit/QA)")
            }

            if (matchedProjects.isNotEmpty() || matchedRepos.isNotEmpty() || isSwarmRequested || isWebSearchRequested || requestedRoles.isNotEmpty()) {
                val elements = (matchedProjects.map { "@${it.name}" } +
                    matchedRepos.map { "@${it.fullName}" } +
                    (if (isSwarmRequested) listOf("@swarm") else emptyList()) +
                    (if (isWebSearchRequested) listOf("@web") else emptyList()) +
                    requestedRoles.map { "@${it.substringBefore(' ').lowercase()}" }
                ).joinToString(", ")
                handle.emitEvent(AgentEvent.Diagnostic("Mentioned Context: $elements", isStderr = false))
            }

            val fullPrompt = buildString {
                append(resolvedPrompt)
                if (isWebSearchRequested) {
                    append("\n\n[Web Search & Grounding Directive]\n")
                    append("The user requested live web research for this query. Perform real-time web searches and use web_fetch to consult authoritative online documentation, official references, and up-to-date resources before answering.\n")
                }
                if (isSwarmRequested) {
                    append("\n\n[Swarm Coordinator Mode]\n")
                    append("The user requested multi-agent swarm execution. Act as Lead Coordinator:\n")
                    append("1) Decompose the task into independent subtasks; assign each a specialist role and a distinct path/scope so parallel subagents never edit the same files.\n")
                    append("2) Spawn independent subagents with invoke_subagent as MULTIPLE tool calls in the SAME turn — they run in parallel (max 3 at a time). Read-only roles (research/architect/auditor/reviewer) are always safe to parallelize.\n")
                    append("3) After reports return, synthesize them, resolve conflicts, and finish with a verification pass (relevant tests/build) before your final answer.\n")
                }
                if (requestedRoles.isNotEmpty()) {
                    append("\n\n[Active Specialist Roles]\n")
                    append("Adopt the following specialist perspectives: ${requestedRoles.joinToString(", ")}. ")
                    append("Structure your findings, code generation, and verification under these respective roles.\n")
                }
                if (matchedProjects.isNotEmpty() || matchedRepos.isNotEmpty()) {
                    append("\n\n[Referenced Projects & Repositories Context]\n")
                    append("The user explicitly referenced external workspace(s) and repository(ies) in this chat:\n")
                    matchedProjects.forEachIndexed { idx, p ->
                        val loc = if (p.isRemote) "Remote Server (${p.serverId})" else "Local Phone Storage"
                        append("${idx + 1}. Project \"${p.name}\"\n")
                        append("   - Location: $loc\n")
                        append("   - Path: ${p.remotePath}\n")
                        if (!p.branch.isNullOrBlank()) append("   - Branch: ${p.branch}\n")
                        if (p.projectTypeId.isNotBlank()) append("   - Project Type: ${p.projectTypeId}\n")
                        if (!p.runtime.isNullOrBlank()) append("   - Runtime: ${p.runtime}\n")
                        if (!p.packageManager.isNullOrBlank()) append("   - Package Manager: ${p.packageManager}\n")
                        if (p.isLocal) {
                            try {
                                val listRes = remoteFileSystem.list(RemoteFileSystem.LOCAL_SERVER_ID, p.remotePath)
                                if (listRes is VmResult.Success) {
                                    val files = listRes.value.take(20).map { if (it.isDirectory) "${it.name}/" else it.name }
                                    if (files.isNotEmpty()) {
                                        append("   - Files: " + files.joinToString(", ") + "\n")
                                    }
                                }
                            } catch (e: Exception) {
                                VmLog.w(LogCategory.AI, TAG, "Failed to list local directory preview for ${p.name}", e)
                            }
                        }
                    }
                    matchedRepos.forEachIndexed { idx, r ->
                        append("${idx + 1}. GitHub Repository \"${r.fullName}\"\n")
                        append("   - Accessible Path: /github/${r.fullName}\n")
                        append("   - Default Branch: ${r.defaultBranch}\n")
                        if (!r.description.isNullOrBlank()) append("   - Description: ${r.description}\n")
                        try {
                            val treeResult = githubRepositoryClient.getRepositoryTree(r.fullName)
                            if (treeResult is VmResult.Success) {
                                val topFiles = treeResult.value.take(25).map { if (it.type == "tree") "${it.path}/" else it.path }
                                if (topFiles.isNotEmpty()) {
                                    append("   - Structure Preview: " + topFiles.joinToString(", ") + "\n")
                                }
                            }
                        } catch (e: Exception) {
                            VmLog.w(LogCategory.AI, TAG, "Failed to pre-fetch repository tree for ${r.fullName}", e)
                        }
                    }
                    if (matchedRepos.isNotEmpty()) {
                        append("You have DIRECT zero-clone access to read and inspect referenced GitHub repositories! Use list_directory('/github/<repo>'), read_file('/github/<repo>/<path>'), and edit_file('/github/<repo>/<path>').\n")
                    }
                    append("Cross-reference and consider all referenced projects above when answering or fulfilling instructions.\n")
                }
                if (staged.remotePaths.isNotEmpty()) {
                    append("\n\nAttached files on the server:\n")
                    append(staged.remotePaths.joinToString("\n") { "- $it" })
                }
                if (staged.inlinedTextFiles.isNotEmpty()) {
                    append("\n\nAttached file contents:\n")
                    append(
                        staged.inlinedTextFiles.entries.joinToString("\n\n") { (name, content) ->
                            "--- $name ---\n$content"
                        },
                    )
                }
            }

            // Capture authoritative prior turns from persistence BEFORE recording the new user prompt,
            // ensuring queued turns automatically inherit answers from turns that ran in background.
            val priorConversation = conversations.get(conversationId)
            val priorHistory = if (request.isNewConversation) {
                emptyList()
            } else {
                conversations.transcript(conversationId).toConversationTurns()
            }

            conversations.appendUserPrompt(conversationId, request.displayPrompt)

            val taskId = tasks.start(
                conversationId = conversationId,
                title = request.displayPrompt,
                projectId = tasks.findProjectId(server, workDir),
            )
            handle.bindTaskId(taskId)

            val currentPrefs = preferenceStore.preferences.first()
            val gdriveToken = readCredentialSecret(currentPrefs.googleDriveTokenCredentialId)
            val gsheetsToken = readCredentialSecret(currentPrefs.googleSheetsTokenCredentialId) ?: gdriveToken
            val allPrefs = preferences.preferences.first()
            val catalogSnapshot = modelCatalog.models.first()
            // Self-heal stale stripped ids persisted by older catalogs: a bare
            // `gemini-4-hydrogen` 404s on pools that require the full prefixed id.
            val resolvedModelId = if (request.selectedModel in catalogSnapshot.ids || catalogSnapshot.ids.isEmpty()) {
                request.selectedModel
            } else {
                catalogSnapshot.ids.firstOrNull { it.endsWith("/${request.selectedModel}") } ?: request.selectedModel
            }

            val config = AgentRunConfig(
                serverId = server,
                workingDirectory = workDir,
                prompt = fullPrompt,
                images = staged.images,
                resumeSessionId = priorConversation?.providerSessionId?.takeIf { it.startsWith(GATEWAY_SESSION_PREFIX) },
                permissionMode = request.permissionMode,
                model = resolvedModelId,
                history = priorHistory,
                autoCompactTokens = allPrefs.agentMaxContextTokens,
                contextChars = UserPreferences.contextChars(allPrefs.aiContextSize),
                squadPreset = request.squadPreset,
                modelContextLimits = catalogSnapshot.contextLimits,
                webAccessEnabled = isWebSearchRequested || allPrefs.aiWebAccessEnabled,
                maxIterations = allPrefs.agentMaxIterations,
                maxCommandsPerRun = allPrefs.agentMaxCommandsPerRun,
                googleDriveToken = gdriveToken,
                googleSheetsToken = gsheetsToken,
            )

            providers.active().run(config).collect { event ->
                handle.emitEvent(event)
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    projectHubClient.syncChatToServer(conversationId)
                } catch (e: Exception) {
                    VmLog.w(LogCategory.AI, TAG, "Background chat sync to server failed", e)
                }
            }
        }
    }

    private suspend fun executeAntigravityTurn(
        handle: AgentExecutionCoordinator.ExecutionHandle,
        request: TurnRequest,
        conversationId: String,
        server: String,
        sessionId: String,
    ) {
        val startedAt = System.currentTimeMillis()
        conversations.appendUserPrompt(conversationId, request.displayPrompt)
        handle.emitEvent(AgentEvent.AssistantDelta("Executing on Antigravity daemon on $server..."))
        when (
            val turnResult = antigravityRemoteBridge.executeTurn(
                serverId = server,
                conversationId = sessionId,
                prompt = request.resolvedPrompt,
                model = request.selectedModel.takeIf { it.isNotBlank() },
            )
        ) {
            is VmResult.Success -> {
                val output = turnResult.value.ifBlank { "Turn executed successfully on Antigravity daemon." }
                handle.emitEvent(AgentEvent.AssistantMessage(output))
                handle.emitEvent(
                    AgentEvent.Completed(
                        sessionId = null,
                        resultText = output,
                        durationMillis = System.currentTimeMillis() - startedAt,
                        costUsd = 0.0,
                        inputTokens = 0L,
                        outputTokens = 0L,
                        isError = false,
                    ),
                )
            }
            is VmResult.Failure -> {
                handle.emitEvent(AgentEvent.Failed(turnResult.error))
            }
        }
    }

    private suspend fun readCredentialSecret(credentialId: String?): String? {
        if (credentialId.isNullOrBlank()) return null
        return when (val res = credentialStore.read(credentialId)) {
            is VmResult.Success -> {
                val value = res.value.useAsString { it }
                res.value.wipe()
                value
            }
            is VmResult.Failure -> null
        }
    }

    private companion object {
        const val TAG = "AgentTurnExecutor"
        const val GATEWAY_SESSION_PREFIX = "omniroute-"
    }
}

private fun List<StoredEntry>.toConversationTurns(): List<ConversationTurn> = mapNotNull { entry ->
    when (entry) {
        is StoredEntry.User -> ConversationTurn(fromUser = true, text = entry.text)
        is StoredEntry.Assistant -> ConversationTurn(fromUser = false, text = entry.text)
        is StoredEntry.Tool -> {
            val outputText = entry.output
            val desc = if (outputText.isNullOrBlank()) {
                "Ran tool ${entry.name}"
            } else {
                "Ran tool ${entry.name}:\n${outputText.take(2000)}"
            }
            ConversationTurn(fromUser = false, text = desc)
        }
        else -> null
    }
}
