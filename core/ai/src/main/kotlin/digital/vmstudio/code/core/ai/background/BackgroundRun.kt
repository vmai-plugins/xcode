package digital.vmstudio.code.core.ai.background

import digital.vmstudio.code.core.network.json.VmLenientJson
import digital.vmstudio.code.core.network.json.jsonLong
import digital.vmstudio.code.core.network.json.jsonString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Whether a session is one the user is attached to, or one running detached. */
enum class BackgroundRunKind { INTERACTIVE, BACKGROUND, UNKNOWN }

enum class BackgroundRunOutcome { RUNNING, BLOCKED, SUCCEEDED, FAILED, CRASHED, STOPPED, ENDED, UNKNOWN }

/**
 * A Claude Code session on the server, as `claude agents --json` reports it.
 *
 * Field names mirror the CLI's output rather than being renamed, so a change in the
 * CLI shows up as a parse gap here rather than as a silently wrong mapping.
 */
data class BackgroundRun(
    /** Short id, e.g. `3f8b10c3`. Only background sessions have one. */
    val id: String?,
    /** Full session UUID, the value `--resume` takes. */
    val sessionId: String?,
    val cwd: String?,
    /** Derived by the CLI from the prompt; used as a title. */
    val name: String?,
    val kind: BackgroundRunKind,
    val status: String?,
    val state: String?,
    val startedAtMillis: Long,
    val pid: Long?,
    val workspaceBranch: String? = null,
    val result: String? = null,
    val conversationId: String? = null,
    val finishedAtMillis: Long? = null,
) {
    /** Only a detached run can be stopped, removed or polled by short id. */
    val isBackground: Boolean get() = kind == BackgroundRunKind.BACKGROUND && id != null

    val outcome: BackgroundRunOutcome
        get() = when (result?.trim()?.lowercase()) {
            "failed", "error" -> BackgroundRunOutcome.FAILED
            "crashed" -> BackgroundRunOutcome.CRASHED
            "stopped", "cancelled", "canceled" -> BackgroundRunOutcome.STOPPED
            "completed", "success" -> BackgroundRunOutcome.SUCCEEDED
            else -> when {
                state.equals("blocked", ignoreCase = true) -> BackgroundRunOutcome.BLOCKED
                state.equals("exited", ignoreCase = true) || status.equals("done", ignoreCase = true) ->
                    BackgroundRunOutcome.ENDED
                status.equals("running", ignoreCase = true) || state.equals("working", ignoreCase = true) ->
                    BackgroundRunOutcome.RUNNING
                else -> BackgroundRunOutcome.UNKNOWN
            }
        }

    fun isVisibleInChat(chatId: String?, branch: String?): Boolean =
        isBackground && if (conversationId == null) {
            workspaceBranch == null || workspaceBranch == branch
        } else {
            conversationId == chatId && workspaceBranch == branch
        }

    val isBlocked: Boolean get() = outcome == BackgroundRunOutcome.BLOCKED
    val isRunning: Boolean get() = outcome == BackgroundRunOutcome.RUNNING
    val isFinished: Boolean get() = !isRunning && !isBlocked && outcome != BackgroundRunOutcome.UNKNOWN
}

/**
 * Parses `claude agents --json` output.
 *
 * Lenient for the same reason the stream parser is: the command writes warnings and
 * update notices to the same stream as the JSON, so the array is located rather than
 * assumed to start at byte zero, and an unparseable payload yields no runs instead of
 * throwing.
 */
object BackgroundRunParser {

    private val json = VmLenientJson

    fun parse(output: String): List<BackgroundRun> = parseOrNull(output).orEmpty()

    internal fun parseOrNull(output: String): List<BackgroundRun>? =
        extractArray(output)?.mapNotNull { element -> (element as? JsonObject)?.toRun() }

    /**
     * Finds the JSON array within otherwise noisy output.
     *
     * The CLI prepends things like "Starting background service…" and appends update
     * notices; anchoring on the first `[` and last `]` survives both.
     */
    private fun extractArray(output: String): JsonArray? {
        val start = output.indexOf('[')
        val end = output.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        val candidate = output.substring(start, end + 1)
        return runCatching { json.parseToJsonElement(candidate) }.getOrNull() as? JsonArray
    }

    private fun JsonObject.toRun() = BackgroundRun(
        id = jsonString("id"),
        sessionId = jsonString("sessionId"),
        cwd = jsonString("cwd"),
        name = jsonString("name"),
        kind = when (jsonString("kind")?.lowercase()) {
            "background" -> BackgroundRunKind.BACKGROUND
            "interactive" -> BackgroundRunKind.INTERACTIVE
            else -> BackgroundRunKind.UNKNOWN
        },
        status = jsonString("status"),
        state = jsonString("state"),
        startedAtMillis = jsonLong("startedAt") ?: 0L,
        pid = jsonLong("pid"),
        workspaceBranch = jsonString("workspaceBranch"),
        result = jsonString("result"),
        conversationId = jsonString("conversationId")?.takeIf { it.isNotBlank() },
        finishedAtMillis = jsonLong("finishedAt")?.takeIf { it > 0 },
    )
}
