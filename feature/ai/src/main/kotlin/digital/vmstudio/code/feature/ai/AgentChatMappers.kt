package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.ai.model.ConversationTurn
import digital.vmstudio.code.core.ai.repository.StoredEntry
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesSource
import kotlinx.coroutines.flow.first

/** Rebuilds a rendered row from what the conversation store persisted. */
internal fun StoredEntry.toTranscriptItem(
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
internal fun List<TranscriptItem>.toConversationTurns(): List<ConversationTurn> = mapNotNull { item ->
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
 * `claude --resume omniroute-â€¦`, which failed on every message.
 */
internal const val GATEWAY_SESSION_PREFIX = "omniroute-"

/** First line of the first message, shortened on a word boundary. */
internal fun chatTitle(prompt: String): String {
    val line = prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    if (line.length <= MAX_TITLE_CHARS) return line.ifEmpty { "New chat" }
    val cut = line.take(MAX_TITLE_CHARS).substringBeforeLast(' ').ifBlank { line.take(MAX_TITLE_CHARS) }
    return "$cut\u2026"
}

private const val MAX_TITLE_CHARS = 48

/** The history budget the user chose in Settings, in characters. */
internal suspend fun UserPreferencesSource.contextChars(): Int =
    UserPreferences.contextChars(preferences.first().aiContextSize)

/** How often running background runs are re-read while their chat is open. */
internal const val BACKGROUND_POLL_MILLIS = 15_000L

/** How long a just-started background run is looked for before it is listed. */
internal const val PENDING_START_MILLIS = 60_000L
