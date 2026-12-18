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
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.google.GoogleWorkspaceTokenProvider
import digital.vmstudio.code.core.git.GitHubPaths
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitResult
import digital.vmstudio.code.core.git.GitService
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ssh.repository.ServerRepository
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
    val workspaceBranch: String?,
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
    private val projectMemory: digital.vmstudio.code.core.ai.background.ProjectMemory,
    private val attachmentStager: AttachmentStager,
    private val gitService: GitService,
    private val remoteFileSystem: RemoteFileSystem,
    private val githubRepositoryClient: GitHubRepositoryClient,
    private val preferences: UserPreferencesSource,
    private val preferenceStore: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
    private val antigravityRemoteBridge: AntigravityRemoteBridge,
    private val projectHubClient: VmProjectHubClient,
    private val googleWorkspaceTokenProvider: GoogleWorkspaceTokenProvider,
    private val serverRepository: ServerRepository,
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
            val stored = conversations.get(conversationId)
            val workspace = GitHubPaths.parseWorkspacePath(workDir)
            if (stored?.workspaceBranch != null && request.workspaceBranch != null &&
                stored.workspaceBranch != request.workspaceBranch
            ) {
                handle.emitEvent(AgentEvent.Failed(VmError.Validation("This chat changed branches. Reopen the project before continuing.")))
                return
            }
            val branch = stored?.workspaceBranch ?: request.workspaceBranch
            if (stored != null && (stored.serverId.orEmpty() != server || stored.workingDirectory.orEmpty() != workDir)) {
                handle.emitEvent(AgentEvent.Failed(VmError.Validation("The saved chat workspace changed. Start a new chat for this target.")))
                return
            }
            if (workspace != null && branch.isNullOrBlank()) {
                handle.emitEvent(AgentEvent.Failed(VmError.Validation("Select a GitHub project with a branch before running this chat.")))
                return
            }
            if (stored != null && stored.workspaceBranch == null && branch != null) {
                conversations.pinWorkspaceBranch(conversationId, branch)
            }
            if (stored == null && request.isNewConversation) {
                when (
                    val created = conversations.create(
                        title = chatTitle(request.displayPrompt),
                        providerId = providers.all().first().kind.name,
                        modelId = request.modelFallbackForRecord,
                        serverId = server.ifBlank { null },
                        workingDirectory = workDir.ifBlank { null },
                        id = conversationId,
                        workspaceBranch = branch,
                    )
                ) {
                    is VmResult.Failure -> {
                        handle.emitEvent(AgentEvent.Failed(created.error))
                        return
                    }
                    is VmResult.Success -> Unit
                }
            }

            if (request.attachmentUriStrings.isEmpty() && isWorkspaceAccessQuestion(request.displayPrompt)) {
                val saved = conversations.appendUserPrompt(conversationId, request.displayPrompt)
                if (saved is VmResult.Failure) {
                    handle.emitEvent(AgentEvent.Failed(saved.error))
                    return
                }
                val startedAt = android.os.SystemClock.elapsedRealtime()
                val target = serverRepository.servers.first().firstOrNull { it.id == server }?.name ?: server
                val (verified, message) = verifySftpWorkspace(remoteFileSystem, server, workDir, target)
                val safeResult = digital.vmstudio.code.core.common.log.SecretRedactor.redact(message)
                handle.emitEvent(AgentEvent.AssistantMessage(safeResult))
                handle.emitEvent(AgentEvent.Completed(
                    sessionId = null,
                    resultText = safeResult,
                    durationMillis = android.os.SystemClock.elapsedRealtime() - startedAt,
                    costUsd = 0.0,
                    inputTokens = 0,
                    outputTokens = 0,
                    isError = !verified,
                ))
                return
            }

            if (branch != null && workspace == null && server.isNotBlank() && !RemoteFileSystem.isLocalServer(server)) {
                val actualBranch = (gitService.currentBranch(server, workDir) as? GitResult.Success)?.value
                if (actualBranch != branch) {
                    handle.emitEvent(AgentEvent.Failed(VmError.Validation(
                        "Expected branch '${branch}' in this VPS folder. Current branch: ${actualBranch ?: "unverified"}.",
                    )))
                    return
                }
            }

            // The daemon bridge cannot enforce a per-turn read-only policy.
            if (request.permissionMode != AgentPermissionMode.PLAN &&
                !request.activeAntigravitySessionId.isNullOrBlank() && server.isNotBlank()
            ) {
                val runtimeContext = buildRuntimeContextPrompt(server, workDir, agentToolsEnabled = true) +
                    projectMemory.contextFor(server, workDir, branch)
                executeAntigravityTurn(
                    handle,
                    request.copy(resolvedPrompt = "$runtimeContext\n\n${request.resolvedPrompt}"),
                    conversationId,
                    server,
                    request.activeAntigravitySessionId,
                )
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
            val mentions = chatMentions(request.displayPrompt)
            if ("git-diff" in mentions && server.isNotBlank() && workDir.isNotBlank()) {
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

            val fileMentions = Regex("""(?<![\w@./+-])@file:\s*([^\s]+)""")
                .findAll(request.displayPrompt)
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
                            (githubRepositoryClient.getFileContent(repo, resolvedPath, branch) as? VmResult.Success)?.value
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

            val reserved = setOf("git-diff", "terminal", "swarm", "web", "architect", "research", "explorer",
                "coder", "developer", "security", "auditor", "tester", "qa", "frontend", "backend", "reviewer")
            val candidateTokens = mentions.filterNot { it.lowercase() in reserved }
            val matchedProjects = candidateTokens.mapNotNull { token ->
                request.availableProjects.singleOrNull { project ->
                    project.name.equals(token, true) || project.name.replace(" ", "-").equals(token, true) ||
                        project.id.equals(token, true)
                }
            }.distinctBy { it.id }
            val names = request.githubRepositories.map { it.fullName }
            val matchedRepos = candidateTokens.mapNotNull { token ->
                val match = matchingRepository(token, names)
                if (match == null && names.count { it.substringAfterLast('/').equals(token, true) } > 1) {
                    handle.emitEvent(AgentEvent.Diagnostic("Multiple repositories match @$token. Use @owner/$token.", false))
                }
                match?.let { fullName ->
                    request.githubRepositories.firstOrNull { it.fullName == fullName } ?: GitHubRepository(
                        id = fullName.hashCode().toLong(), fullName = fullName, description = null,
                        defaultBranch = "HEAD", cloneUrl = "https://github.com/$fullName.git", isPrivate = false,
                    )
                }
            }.distinctBy { it.fullName.lowercase() }

            val commands = mentions.map { it.lowercase() }.toSet()
            val isSwarmRequested = "swarm" in commands
            val isWebSearchRequested = "web" in commands
            val requestedRoles = buildList {
                if ("architect" in commands) add("Architect (System Design)")
                if ("research" in commands || "explorer" in commands) add("Researcher (Codebase & Symbols)")
                if ("coder" in commands || "developer" in commands) add("Developer (Implementation)")
                if ("security" in commands || "auditor" in commands) add("Auditor (Security & Vulnerabilities)")
                if ("tester" in commands || "qa" in commands) add("Tester (QA & Edge Cases)")
                if ("frontend" in commands) add("Frontend (UI/Web/Compose)")
                if ("backend" in commands) add("Backend (APIs/Databases)")
                if ("reviewer" in commands) add("Reviewer (Diff Audit/QA)")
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

            val memory = projectMemory.contextFor(server, workDir, branch)
            val fullPrompt = buildString {
                append(resolvedPrompt)
                append(memory)
                if (isWebSearchRequested) {
                    append("\n\n[Web Search & Grounding Directive]\n")
                    append("The user requested live web research for this query. Perform real-time web searches and use web_fetch to consult authoritative online documentation, official references, and up-to-date resources before answering.\n")
                }
                if (isSwarmRequested) {
                    append("\n\n[Swarm Coordinator Mode]\n")
                    append("The user requested multi-agent swarm execution across projects. ")
                    append("Act as the Lead Coordinator: decompose this task into parallel subtasks per project workspace, ")
                    append("specify execution steps and file modifications for each project separately, and highlight dependencies.\n")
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
                        append("   - Workspace path: /github/${r.fullName}\n")
                        append("   - Default ref: ${r.defaultBranch}\n")
                        if (!r.description.isNullOrBlank()) append("   - Description: ${r.description}\n")
                        try {
                            val ref = branch?.takeIf { workspace?.repoFullName.equals(r.fullName, ignoreCase = true) }
                                ?: r.defaultBranch
                            val treeResult = githubRepositoryClient.getRepositoryTree(r.fullName, ref = ref)
                            if (treeResult is VmResult.Success) {
                                append("   - Verified tree read at $ref. Write permission is unknown.\n")
                                val topFiles = treeResult.value.take(25).map { if (it.type == "tree") "${it.path}/" else it.path }
                                if (topFiles.isNotEmpty()) {
                                    append("   - Structure Preview: " + topFiles.joinToString(", ") + "\n")
                                }
                            } else {
                                append("   - Tree unavailable. Report unverified access and do not assume file contents.\n")
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            append("   - Tree lookup failed. Access is unverified.\n")
                            VmLog.w(LogCategory.AI, TAG, "Failed to pre-fetch repository tree for ${r.fullName}", e)
                        }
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
            val driveAccess = googleWorkspaceTokenProvider.chatAccess()
            val gsheetsToken = readCredentialSecret(currentPrefs.googleSheetsTokenCredentialId)
            val allPrefs = preferences.preferences.first()
            val runtimePrompt = buildRuntimeContextPrompt(
                serverId = server,
                workingDirectory = workDir,
                agentToolsEnabled = allPrefs.aiToolsEnabled,
            )

            val config = AgentRunConfig(
                serverId = server,
                workingDirectory = workDir,
                workspaceBranch = branch,
                prompt = fullPrompt,
                images = staged.images,
                resumeSessionId = priorConversation?.providerSessionId?.takeIf { it.startsWith(GATEWAY_SESSION_PREFIX) },
                permissionMode = request.permissionMode,
                model = request.selectedModel,
                history = priorHistory,
                autoCompactTokens = allPrefs.agentMaxContextTokens,
                contextChars = UserPreferences.contextChars(allPrefs.aiContextSize),
                squadPreset = request.squadPreset,
                systemPrompt = runtimePrompt,
                webAccessEnabled = isWebSearchRequested || allPrefs.aiWebAccessEnabled,
                maxIterations = allPrefs.agentMaxIterations,
                maxCommandsPerRun = allPrefs.agentMaxCommandsPerRun,
                driveAccess = driveAccess,
                googleSheetsToken = gsheetsToken,
                sharedDriveAvailable = currentPrefs.hubUserTokenCredentialId != null ||
                    currentPrefs.hubApiKeyCredentialId != null,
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

    private suspend fun buildRuntimeContextPrompt(
        serverId: String,
        workingDirectory: String,
        agentToolsEnabled: Boolean,
    ): String {
        val target = runCatching { serverRepository.servers.first().firstOrNull { it.id == serverId } }.getOrNull()
        val githubConnected = runCatching { githubRepositoryClient.hasToken() }.getOrDefault(false)
        return buildString {
            append("Runtime context: You are X-Codes running inside the user's development app. ")
            append("The selected workspace path is '").append(workingDirectory.ifBlank { "(none selected)" }).append("'. ")
            if (workingDirectory.startsWith("/github/", ignoreCase = true) || serverId == "github") {
                append("This is a GitHub virtual workspace, not a shell on a VPS. Inspect the repository using GitHub-aware file tools. ")
            } else if (serverId.isNotBlank() && RemoteFileSystem.isLocalServer(serverId)) {
                append("The selected execution target is this phone's local workspace, not a remote VPS. ")
            } else if (serverId.isNotBlank()) {
                append("Selected execution target: ")
                if (target != null) append("'").append(target.name).append("' (configured server). ")
                else append("'").append(serverId).append("'. ")
                append("A saved target is not proof it is currently reachable; verify with an available tool before claiming live connectivity. ")
            } else if (workingDirectory.isBlank()) {
                append("No remote execution target is selected for this chat. ")
            }
            append("GitHub authentication is ").append(if (githubConnected) "configured" else "not configured").append(" in X-Codes. ")
            append("Do not claim that you cannot see a repository, VPS, phone, or external connection merely because you are a language model. ")
            if (agentToolsEnabled) {
                append("Agent tools are enabled. When asked to inspect the current repository, connection, or environment, use the available tools first and report what they actually confirm. ")
                append("For coding tasks, inspect the relevant files and existing changes before editing. Keep edits scoped to the request. ")
                append("After edits, use the available tools to run the repository's relevant checks. Use check output to fix regressions introduced by the change and verify again. ")
                append("In the handoff, name the changed files and distinguish checks that passed, failed, or could not be run. Only report results backed by tool output. ")
            } else {
                append("Agent tools are off for this turn. The app can still perform its built-in Verify VPS folder check separately. Never claim the folder was inspected without evidence. ")
            }
            append("Never claim a configured GitHub token or saved server is online until a real request succeeds.")
        }
    }

    private companion object {
        const val TAG = "AgentTurnExecutor"
        const val GATEWAY_SESSION_PREFIX = "omniroute-"
    }
}

private fun List<StoredEntry>.toConversationTurns(): List<ConversationTurn> = mapNotNull { entry ->
    when (entry) {
        is StoredEntry.User -> entry.text.takeUnless { it == LEGACY_COMPACTION_NOTICE }
            ?.let { ConversationTurn(fromUser = true, text = it) }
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
