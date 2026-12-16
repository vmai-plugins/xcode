package digital.vmstudio.code.core.ai.background

import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import digital.vmstudio.code.core.ai.model.ConversationTurn
import digital.vmstudio.code.core.ai.omniroute.OmniRouteDialect
import digital.vmstudio.code.core.ai.omniroute.OmniRouteProvider
import digital.vmstudio.code.core.ai.omniroute.alternating
import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ssh.command.CommandLimits
import digital.vmstudio.code.core.ssh.command.shellQuotePath
import digital.vmstudio.code.core.ssh.command.CommandGuard
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs the OmniRoute agent loop on the server instead of on the phone, so a task
 * keeps going when the screen is off or the app is closed.
 *
 * The runner is a single standard-library Python script (bundled as a resource)
 * that the app copies to `~/.xcodes/bin` over SSH and starts detached. It calls the
 * gateway itself and records progress in `~/.xcodes/runs/<id>`; the app lists,
 * reads and stops runs with short SSH commands. Its runs use ids starting with
 * [RUN_ID_PREFIX], which is how [BackgroundAgentRunner] tells them apart from
 * Claude Code's.
 *
 * Unattended, so nothing can ask for approval: read-only tools in Plan and Ask
 * modes, file edits in Auto-edit, commands only in Full auto. Production servers
 * only get read-only runs.
 */
@Singleton
class OmniRouteBackgroundRunner @Inject constructor(
    private val commandGuard: CommandGuard,
    private val remoteFileSystem: RemoteFileSystem,
    private val serverRepository: ServerRepository,
    private val omniRoute: OmniRouteProvider,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    @Suppress("LongParameterList")
    suspend fun start(
        serverId: String,
        workingDirectory: String,
        prompt: String,
        model: String,
        permissionMode: AgentPermissionMode,
        history: List<ConversationTurn>,
        contextChars: Int,
        workspaceBranch: String? = null,
        conversationId: String? = null,
    ): VmResult<String> = withContext(ioDispatcher) {
        val mode = when (val resolved = modeFor(serverId, permissionMode)) {
            is VmResult.Failure -> return@withContext resolved
            is VmResult.Success -> resolved.value
        }
        val home = when (val installed = ensureInstalled(serverId)) {
            is VmResult.Failure -> return@withContext installed
            is VmResult.Success -> installed.value
        }
        val access = when (val gateway = omniRoute.gatewayAccess(model)) {
            is VmResult.Failure -> return@withContext gateway
            is VmResult.Success -> gateway.value
        }

        val runId = RUN_ID_PREFIX + randomHex()
        val runDir = "$home/.xcodes/runs/$runId"
        // The runner sends history then the prompt; both are made to alternate here,
        // since a stopped run leaves a prompt with no reply in the history.
        val turns = (history + ConversationTurn(fromUser = true, text = prompt)).alternating()
        val task = buildJsonObject {
            put("base_url", access.baseUrl)
            val isAnthropic = access.dialect == OmniRouteDialect.ANTHROPIC_MESSAGES
            put("dialect", if (isAnthropic) "anthropic" else "openai")
            put("model", model)
            put("prompt", turns.lastOrNull()?.text ?: prompt)
            put("cwd", workingDirectory)
            workspaceBranch?.let { put("workspace_branch", it) }
            conversationId?.let { put("conversation_id", it) }
            put("mode", mode)
            put("context_chars", contextChars)
            put("system_prompt", systemPrompt(workingDirectory, mode))
            putJsonArray("history") {
                turns.dropLast(1).forEach { turn ->
                    addJsonObject {
                        put("role", if (turn.fromUser) "user" else "assistant")
                        put("content", turn.text)
                    }
                }
            }
        }.toString()

        // The run directory is created 0700 first, so the key file written into it
        // is never readable by other users, even for the moment before the runner
        // reads and deletes it. Both go over SFTP, never on a command line.
        val keyText = access.key.copyBytes()
        try {
            val created = execute(serverId, "mkdir -m 700 ${quote(runDir)}")
            if (created is VmResult.Failure) return@withContext created
            val staged = remoteFileSystem.writeText(serverId, "$runDir/task.json", task)
                .then { remoteFileSystem.writeText(serverId, "$runDir/key", String(keyText, Charsets.UTF_8)) }
            if (staged is VmResult.Failure) {
                remoteFileSystem.delete(serverId, runDir, recursive = true)
                return@withContext staged
            }
            when (val result = execute(serverId, launchCommand(home, runDir, workingDirectory))) {
                is VmResult.Failure -> {
                    // SSH can disconnect after the worker starts. Preserve its run record
                    // and remove any gateway key that the worker has yet to consume.
                    remoteFileSystem.delete(serverId, "$runDir/key")
                    result
                }
                is VmResult.Success -> {
                    VmLog.i(LogCategory.AI, TAG, "Server-side run $runId started")
                    VmResult.Success(runId)
                }
            }
        } finally {
            keyText.fill(0)
            access.key.wipe()
        }
    }

    /** Runs recorded on the server, newest first; empty when the runner was never installed. */
    suspend fun list(
        serverId: String,
        workingDirectory: String? = null,
        conversationId: String? = null,
    ): VmResult<List<BackgroundRun>> = withContext(ioDispatcher) {
        val scope = workingDirectory?.let { " " + quote(it) }.orEmpty()
        val chat = conversationId?.let { " " + quote(it) }.orEmpty()
        val command = "if [ -e ~/$RUNNER_PATH ]; then $RUNNER list$scope$chat; else echo '[]'; fi"
        when (val result = execute(serverId, command)) {
            is VmResult.Failure -> result
            is VmResult.Success -> BackgroundRunParser.parseOrNull(result.value)?.let { VmResult.Success(it) }
                ?: VmResult.Failure(VmError.Command(summary = "Could not read the VPS run list"))
        }
    }

    /** The general listing is capped. Never infer removal from an absent list entry. */
    suspend fun get(serverId: String, runId: String): VmResult<BackgroundRun?> = withContext(ioDispatcher) {
        when (val result = execute(serverId, "$RUNNER status ${quote(runId)}", "VPS run status unavailable")) {
            is VmResult.Failure -> result
            is VmResult.Success -> {
                val run = BackgroundRunParser.parseOrNull(result.value)?.singleOrNull()
                when {
                    result.value.trim() == "[]" -> VmResult.Success(null)
                    run != null && run.id == runId -> VmResult.Success(run)
                    else -> VmResult.Failure(VmError.Command(summary = "VPS did not confirm this run ID"))
                }
            }
        }
    }

    suspend fun logs(serverId: String, runId: String): VmResult<String> = withContext(ioDispatcher) {
        val id = quote(runId)
        execute(
            serverId,
            "test -d ~/.xcodes/runs/$id && $RUNNER logs $id",
            failureSummary = "The VPS run timeline is unavailable",
        )
    }

    suspend fun stop(serverId: String, runId: String): VmResult<Unit> =
        withContext(ioDispatcher) { execute(serverId, "$RUNNER stop ${quote(runId)}").map() }

    suspend fun remove(serverId: String, runId: String): VmResult<Unit> =
        withContext(ioDispatcher) { execute(serverId, "$RUNNER rm ${quote(runId)}").map() }

    // --- internals -----------------------------------------------------------------

    private suspend fun modeFor(serverId: String, permissionMode: AgentPermissionMode): VmResult<String> {
        val mode = when (permissionMode) {
            AgentPermissionMode.PLAN, AgentPermissionMode.MANUAL -> "plan"
            AgentPermissionMode.ACCEPT_EDITS -> "edit"
            AgentPermissionMode.BYPASS -> "full"
        }
        if (mode == "plan") return VmResult.Success(mode)
        val server = when (val found = serverRepository.get(serverId)) {
            is VmResult.Failure -> return found
            is VmResult.Success -> found.value
        }
        return if (server.environment == ServerEnvironment.PRODUCTION) {
            VmResult.Failure(
                VmError.Ai(
                    summary = "Unattended changes are off for production servers",
                    reason = "A background run cannot ask before editing or running commands.",
                    suggestedAction = "Use Plan mode for a background run here, or run it in the foreground.",
                    retryable = false,
                    provider = "omniroute",
                ),
            )
        } else {
            VmResult.Success(mode)
        }
    }

    /** Copies the runner to the server when it is missing or outdated; returns the home directory. */
    private suspend fun ensureInstalled(serverId: String): VmResult<String> {
        val probe = "mkdir -p ~/.xcodes/bin ~/.xcodes/runs && chmod 700 ~/.xcodes ~/.xcodes/runs && " +
            "echo \"HOME=\$HOME\" && " +
            "(command -v python3 >/dev/null && echo PYTHON=yes || echo PYTHON=no) && " +
            "(python3 ~/.xcodes/bin/xcodes_agent.py version 2>/dev/null | sed 's/^/VERSION=/' || true)"
        val output = when (val result = execute(serverId, probe)) {
            is VmResult.Failure -> return result
            is VmResult.Success -> result.value
        }
        val values = output.lines().mapNotNull { line ->
            val name = line.substringBefore('=', "")
            if (name.isEmpty()) null else name to line.substringAfter('=').trim()
        }.toMap()
        val home = values["HOME"]?.takeIf { it.startsWith("/") }
            ?: return VmResult.Failure(installError("Could not find the home directory on the server."))
        if (values["PYTHON"] != "yes") {
            return VmResult.Failure(
                installError(
                    "Python 3 is needed on the server. Install it (e.g. apt install python3) and try again.",
                ),
            )
        }
        if (values["VERSION"] == RUNNER_VERSION) return VmResult.Success(home)

        val script = javaClass.getResourceAsStream(RUNNER_RESOURCE)?.bufferedReader()?.use { it.readText() }
            ?: return VmResult.Failure(installError("The runner is missing from this build of the app."))
        return when (val written = remoteFileSystem.writeText(serverId, "$home/$RUNNER_PATH", script)) {
            is VmResult.Failure -> written
            is VmResult.Success -> VmResult.Success(home)
        }
    }

    private fun launchCommand(home: String, runDir: String, workingDirectory: String): String {
        val run = "python3 ${quote("$home/$RUNNER_PATH")} run ${quote(runDir)} " +
            "> ${quote("$runDir/stdout.log")} 2>&1 < /dev/null"
        // setsid detaches from the SSH session so closing it cannot stop the run.
        // `|| exit 1`: with `&&` the trailing `echo started` still ran after a failed
        // cd, so a missing folder looked like a successful start.
        return "cd ${shellQuotePath(workingDirectory)} || exit 1; " +
            "if command -v setsid >/dev/null; then setsid nohup $run & else nohup $run & fi; echo started"
    }

    private suspend fun execute(
        serverId: String,
        command: String,
        failureSummary: String = "The server refused to start the run",
    ): VmResult<String> =
        run {
            when (val result = commandGuard.run(serverId, command, CommandLimits.QUICK, requestedByAgent = true)) {
                is VmResult.Failure -> result
                // A command that ran but failed (a missing folder for `cd`, a refused
                // mkdir) used to count as success: the run was reported as started
                // and the cleanup that removes the gateway key never ran.
                is VmResult.Success -> if (result.value.isSuccess) {
                    VmResult.Success(result.value.combinedOutput())
                } else {
                    VmResult.Failure(
                        VmError.Command(
                            summary = failureSummary,
                            reason = result.value.combinedOutput().trim().take(MAX_ERROR_CHARS)
                                .ifBlank { "Exit code ${result.value.exitCode}" },
                        ),
                    )
                }
            }
        }

    private fun systemPrompt(workingDirectory: String, mode: String): String = buildString {
        append("You are an autonomous coding agent working in $workingDirectory on a server. ")
        append("Nobody is watching this run, so finish the task on your own and end with a short summary. ")
        append("Inspect before changing: list_directory, read_file, grep_search. ")
        append("Use web_fetch for documentation. ")
        when (mode) {
            "plan" -> append("This run is read-only: investigate and report, do not try to change files. ")
            "edit" -> append("You may edit files with edit_file and write_file; you cannot run commands. ")
            else -> append("You may edit files and run commands (builds, tests, git); check command output. ")
        }
        append("The user reads results on a phone: be brief.")
    }

    private fun installError(reason: String) = VmError.Ai(
        summary = "Could not set up background runs on the server",
        reason = reason,
        retryable = false,
        provider = "omniroute",
    )

    private fun randomHex(): String {
        val bytes = ByteArray(RUN_ID_BYTES).also(SecureRandom()::nextBytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private inline fun <T, R> VmResult<T>.then(next: (T) -> VmResult<R>): VmResult<R> = when (this) {
        is VmResult.Failure -> this
        is VmResult.Success -> next(value)
    }

    private fun VmResult<String>.map(): VmResult<Unit> = when (this) {
        is VmResult.Failure -> this
        is VmResult.Success -> VmResult.Success(Unit)
    }

    companion object {
        const val RUN_ID_PREFIX = "xo-"
        private const val TAG = "OmniRouteBackground"
        internal const val RUNNER_VERSION = "8"
        private const val RUNNER_RESOURCE = "/xcodes/xcodes_agent.py"
        private const val RUNNER_PATH = ".xcodes/bin/xcodes_agent.py"
        private const val RUNNER = "python3 ~/.xcodes/bin/xcodes_agent.py"
        private const val RUN_ID_BYTES = 4
        private const val MAX_ERROR_CHARS = 300

        /** Single-quotes for the shell via shared common helper. */
        fun quote(value: String): String =
            digital.vmstudio.code.core.common.format.shellQuote(value)
    }
}
