package digital.vmstudio.code.core.ai.model

import digital.vmstudio.code.core.common.error.VmError

/**
 * What the UI observes while an agent runs.
 *
 * Provider-neutral on purpose. The Claude Code CLI's `stream-json` shape and a
 * future OmniRoute HTTP stream are wire formats; both are translated into these
 * events at their boundary, so the chat screen, the task record and the diff viewer
 * never learn which provider produced them.
 */
sealed interface AgentEvent {

    /** First event of a run. Carries the id needed to resume the conversation. */
    data class SessionStarted(
        val sessionId: String,
        val workingDirectory: String?,
        val model: String?,
        val availableTools: List<String>,
    ) : AgentEvent

    /** A complete assistant message. */
    data class AssistantMessage(val text: String) : AgentEvent

    /**
     * A fragment of the reply as it is generated.
     *
     * Emitted alongside [AssistantMessage], not instead of it: the complete message
     * still arrives and remains authoritative. The UI shows deltas as they land so
     * the reply appears to type rather than materialising in one block, then swaps in
     * the finished text.
     */
    data class AssistantDelta(val text: String) : AgentEvent

    /** Reasoning the model chose to surface. Rendered distinctly from the answer. */
    data class Reasoning(val text: String) : AgentEvent

    /**
     * The agent invoked a tool.
     *
     * [summary] is a short human rendering derived from the arguments, so the chat
     * can say "Edited src/Main.kt" rather than printing a JSON blob.
     */
    data class ToolStarted(
        val toolUseId: String,
        val name: String,
        val summary: String,
        val argumentsJson: String,
        val affectedPath: String? = null,
    ) : AgentEvent

    data class ToolFinished(
        val toolUseId: String,
        val isError: Boolean,
        val output: String,
    ) : AgentEvent

    /** A specialized subagent was spawned by the lead coordinator. */
    data class SubagentSpawned(
        val subagentId: String,
        val role: String,
        val prompt: String,
    ) : AgentEvent

    /** A subagent completed its execution task. */
    data class SubagentCompleted(
        val subagentId: String,
        val role: String,
        val summary: String,
        val isError: Boolean,
    ) : AgentEvent

    /** Terminal event of a successful run. */
    data class Completed(
        val sessionId: String?,
        val resultText: String?,
        val durationMillis: Long,
        val costUsd: Double,
        val inputTokens: Long,
        val outputTokens: Long,
        val isError: Boolean,
    ) : AgentEvent

    /** Terminal event of a failed run. */
    data class Failed(val error: VmError) : AgentEvent

    /**
     * A line the provider emitted that was not part of the protocol.
     *
     * Kept rather than discarded because the CLI writes diagnostics and warnings to
     * stdout alongside its JSON, and silently swallowing them is how an
     * authentication or configuration failure turns into an agent that appears to do
     * nothing at all.
     */
    data class Diagnostic(val line: String, val isStderr: Boolean) : AgentEvent
}

/** How much freedom the agent has for a run. Maps onto the provider's own controls. */
enum class AgentPermissionMode {
    /** Propose a plan; make no changes. */
    PLAN,

    /** Apply file edits without asking; still ask for other tools. */
    ACCEPT_EDITS,

    /** Ask before anything with an effect. */
    MANUAL,

    /** No prompting. Only offered for throwaway or sandboxed servers. */
    BYPASS,
}

/** Pre-configured Agent Squad roles with specialized system prompts and workflows. */
enum class AgentSquadPreset(
    val id: String,
    val title: String,
    val description: String,
    val promptInstruction: String,
) {
    FULL_STACK(
        id = "full_stack",
        title = "Full-Stack Dev",
        description = "Balanced coding, debugging, and terminal operations",
        promptInstruction = "",
    ),
    ARCHITECT(
        id = "architect",
        title = "Architect",
        description = "High-level design, specifications, and planning",
        promptInstruction = "Role: Principal Software Architect. Focus on architecture, clean modular design, " +
            "contracts, and scalability before proposing code modifications.",
    ),
    SECURITY_AUDITOR(
        id = "auditor",
        title = "Auditor",
        description = "Security review, vulnerability scanning, and hardening",
        promptInstruction = "Role: Senior Security Auditor. Actively audit all targeted files for security " +
            "vulnerabilities (injection, leaking secrets, unsafe operations) and propose hardened solutions.",
    ),
    TEST_ENGINEER(
        id = "tester",
        title = "Test QA",
        description = "TDD, unit testing, and test coverage automation",
        promptInstruction = "Role: Lead QA Engineer. Prioritize test coverage: verify all edge cases and " +
            "generate unit/integration tests for every function modified.",
    ),
}

@Suppress("LongParameterList")
data class AgentRunConfig(
    val serverId: String,
    /** Absolute path on the server. The agent's filesystem scope. */
    val workingDirectory: String,
    val prompt: String,
    /** Resume an existing conversation, or null to start a new one. */
    val resumeSessionId: String? = null,
    val permissionMode: AgentPermissionMode = AgentPermissionMode.PLAN,
    /** Tool allowlist, e.g. `Edit`, `Bash(git *)`. Empty means the provider default. */
    val allowedTools: List<String> = emptyList(),
    val disallowedTools: List<String> = emptyList(),
    /** Removes the command-running tools entirely. */
    val restricted: Boolean = false,
    val model: String? = null,
    /**
     * Context window at which the CLI auto-compacts, in tokens.
     *
     * The one agent limit this app can actually enforce: the loop and the tool calls
     * belong to Claude Code, but the context budget is a flag it accepts.
     */
    val autoCompactTokens: Int? = null,
    /**
     * Optional system prompt appended to the session.
     */
    val systemPrompt: String? = null,
    /**
     * Earlier turns of this chat as plain text, oldest first. Lets a backend
     * without its own server-side session (the HTTP gateway) continue a chat
     * reopened after the app restarted. Claude Code ignores it and resumes by id.
     */
    val history: List<ConversationTurn> = emptyList(),
    /**
     * Images attached to this prompt, sent inline to gateway models that accept
     * them. Claude Code reads the uploaded copy named in the prompt instead.
     */
    val images: List<ImageAttachment> = emptyList(),
    /** History budget in characters for gateway models; null uses the built-in default. */
    val contextChars: Int? = null,
    /** Whether web_fetch tool is permitted to fetch public URLs. */
    val webAccessEnabled: Boolean = true,
    /** Maximum model iteration turns before stopping. */
    val maxIterations: Int? = null,
    /** Maximum command tool invocations allowed per run. */
    val maxCommandsPerRun: Int? = null,
    /** Pre-configured squad preset defining specialized system instructions. */
    val squadPreset: AgentSquadPreset = AgentSquadPreset.FULL_STACK,
    val driveAccess: DriveAccess? = null,
    val googleSheetsToken: String? = null,
    val sharedDriveAvailable: Boolean = false,
    val workspaceBranch: String? = null,
) {
    companion object {
        /**
         * Appended to Claude Code's own system prompt on every run. Kept generic: the
         * app talks to arbitrary servers, so nothing here may assume a particular
         * machine, toolchain or project.
         */
        const val DEFAULT_MOBILE_PROMPT =
            "The user is reading on a phone. Be brief: report findings and results, " +
                "not every step. For work with three or more steps, keep a task list " +
                "with your task tools and update each task's status as you go."
    }
}

/** One message of an earlier exchange, as the user saw it. */
data class ConversationTurn(val fromUser: Boolean, val text: String)

/** An image attached to a prompt, as base64 for inline delivery. */
data class ImageAttachment(val mediaType: String, val base64Data: String)

fun interface DriveAccess {
    suspend fun execute(request: suspend (String) -> digital.vmstudio.code.core.common.result.VmResult<String>):
        digital.vmstudio.code.core.common.result.VmResult<String>
}
