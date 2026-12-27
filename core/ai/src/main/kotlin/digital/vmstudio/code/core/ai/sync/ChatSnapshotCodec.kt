package digital.vmstudio.code.core.ai.sync

import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import digital.vmstudio.code.core.database.entity.ToolExecutionEntity
import digital.vmstudio.code.core.database.entity.ToolExecutionStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

internal const val CHAT_SNAPSHOT_VERSION = 3

/** Strictly parsed cloud snapshot; malformed conversations are reported, not invented. */
internal data class ParsedChatSnapshot(
    val version: Int,
    val exportedAtMillis: Long,
    val accountEmail: String?,
    val conversations: List<ConversationEntity>,
    val messagesByConversation: Map<String, List<MessageEntity>>,
    val toolsByConversation: Map<String, List<ToolExecutionEntity>>,
    val tombstones: Map<String, Long>,
    val malformedConversations: List<String>,
    val rejectedReason: String? = null,
) {
    val isRejected: Boolean get() = rejectedReason != null
}

internal fun normalizeAccountEmail(raw: String?): String? =
    raw?.trim()?.lowercase()?.takeIf {
        it.isNotBlank() && '@' in it && it != UserPreferences.GOOGLE_PLACEHOLDER_EMAIL
    }

internal fun accountStorageKey(email: String?): String? {
    val normalized = normalizeAccountEmail(email) ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(normalized.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString("") { "%02x".format(it) }
}

internal fun driveBackupFileName(email: String?): String {
    val key = accountStorageKey(email)
    return if (key != null) "xcodes-chat-history-v1-$key.json" else LEGACY_DRIVE_BACKUP_FILE_NAME
}

internal const val LEGACY_DRIVE_BACKUP_FILE_NAME = "xcodes-chat-history-v1.json"

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

private fun JsonObject.requiredString(key: String): String? =
    stringOrNull(key)?.takeIf { it.isNotBlank() }

private fun JsonObject.longOrNull(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.toLongOrNull()

private fun JsonObject.intOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.toIntOrNull()

private fun JsonObject.boolOrDefault(key: String, default: Boolean): Boolean =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.toBooleanStrictOrNull() ?: default

private fun JsonObject.arrayOrEmpty(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

/**
 * Validates the entire snapshot shape strictly. Missing IDs, timestamps, roles,
 * statuses or duplicate sequences mark only that conversation malformed so a
 * single corrupt chat never blocks restoring the other nine.
 */
@Suppress("LongMethod")
internal fun parseChatSnapshot(root: JsonObject): ParsedChatSnapshot {
    val version = root.intOrNull("version")
        ?: return rejectedSnapshot("Snapshot is missing its version field.")
    if (version !in 1..CHAT_SNAPSHOT_VERSION) {
        return rejectedSnapshot("Unsupported chat snapshot version $version (supported: 1..$CHAT_SNAPSHOT_VERSION).")
    }
    val exportedAt = root.longOrNull("exportedAtMillis")?.takeIf { it >= 0L } ?: 0L
    val accountEmail = normalizeAccountEmail(root.stringOrNull("accountEmail"))
    val tombstones = parseTombstones(root)
    val malformed = mutableListOf<String>()

    val conversations = linkedMapOf<String, ConversationEntity>()
    root.arrayOrEmpty("conversations").forEachIndexed { index, obj ->
        val id = obj.requiredString("id")
        if (id == null) {
            malformed += "conversation[$index] (missing id)"
            return@forEachIndexed
        }
        if (conversations.containsKey(id)) {
            conversations.remove(id)
            malformed += "$id (duplicate conversation id)"
            return@forEachIndexed
        }
        val conversation = parseConversation(obj, id)
        if (conversation is ParseResult.Bad) {
            malformed += "$id (${conversation.reason})"
        } else {
            conversations[id] = (conversation as ParseResult.Good).value
        }
    }

    val malformedConversationIds = malformed.mapNotNull { label -> label.substringBefore(" (").takeIf { it.isNotBlank() } }.toSet()
    val badConversations = malformedConversationIds.toMutableSet()
    val messagesByConversation = parseMessages(root, conversations, badConversations, malformed).toMutableMap()
    val toolsByConversation = parseTools(root, conversations, badConversations, malformed).toMutableMap()

    for (badId in badConversations) {
        conversations.remove(badId)
        messagesByConversation.remove(badId)
        toolsByConversation.remove(badId)
    }
    return ParsedChatSnapshot(
        version = version,
        exportedAtMillis = exportedAt,
        accountEmail = accountEmail,
        conversations = conversations.values.toList(),
        messagesByConversation = messagesByConversation,
        toolsByConversation = toolsByConversation,
        tombstones = tombstones,
        malformedConversations = malformed.distinct(),
    )
}

private fun rejectedSnapshot(reason: String): ParsedChatSnapshot = ParsedChatSnapshot(
    version = 0,
    exportedAtMillis = 0L,
    accountEmail = null,
    conversations = emptyList(),
    messagesByConversation = emptyMap(),
    toolsByConversation = emptyMap(),
    tombstones = emptyMap(),
    malformedConversations = emptyList(),
    rejectedReason = reason,
)

private sealed interface ParseResult<out T> {
    data class Good<T>(val value: T) : ParseResult<T>
    data class Bad(val reason: String) : ParseResult<Nothing>
}

private fun parseConversation(obj: JsonObject, id: String): ParseResult<ConversationEntity> {
    val title = obj.stringOrNull("title") ?: return ParseResult.Bad("missing title")
    val providerId = obj.requiredString("providerId") ?: return ParseResult.Bad("missing providerId")
    val modelId = obj.stringOrNull("modelId") ?: return ParseResult.Bad("missing modelId")
    val createdAt = obj.longOrNull("createdAtMillis")?.takeIf { it > 0L }
        ?: return ParseResult.Bad("missing or invalid createdAtMillis")
    val updatedAt = obj.longOrNull("updatedAtMillis")?.takeIf { it > 0L }
        ?: return ParseResult.Bad("missing or invalid updatedAtMillis")
    val promptTokens = obj.longOrNull("promptTokens") ?: 0L
    val completionTokens = obj.longOrNull("completionTokens") ?: 0L
    if (promptTokens < 0L || completionTokens < 0L) {
        return ParseResult.Bad("negative token count")
    }
    return ParseResult.Good(
        ConversationEntity(
            id = id,
            title = title,
            projectId = obj.stringOrNull("projectId")?.takeIf { it.isNotBlank() },
            serverId = obj.stringOrNull("serverId")?.takeIf { it.isNotBlank() },
            workingDirectory = obj.stringOrNull("workingDirectory")?.takeIf { it.isNotBlank() },
            providerId = providerId,
            modelId = modelId,
            providerSessionId = obj.stringOrNull("providerSessionId")?.takeIf { it.isNotBlank() },
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            createdAtMillis = createdAt,
            updatedAtMillis = updatedAt,
            isArchived = obj.boolOrDefault("isArchived", false),
        ),
    )
}

private fun parseTombstones(root: JsonObject): Map<String, Long> {
    val out = linkedMapOf<String, Long>()
    root.arrayOrEmpty("tombstones").forEach { obj ->
        val id = obj.requiredString("id") ?: return@forEach
        val deletedAt = obj.longOrNull("deletedAtMillis")?.takeIf { it > 0L } ?: return@forEach
        if (deletedAt > (out[id] ?: 0L)) out[id] = deletedAt
    }
    return out
}

@Suppress("LongMethod")
private fun parseMessages(
    root: JsonObject,
    conversations: Map<String, ConversationEntity>,
    badConversations: MutableSet<String>,
    malformed: MutableList<String>,
): Map<String, List<MessageEntity>> {
    val grouped = linkedMapOf<String, MutableList<MessageEntity>>()
    val seenIdsByConversation = mutableMapOf<String, MutableSet<String>>()
    val seenSequencesByConversation = mutableMapOf<String, MutableSet<Long>>()
    root.arrayOrEmpty("messages").forEachIndexed { index, obj ->
        val convId = obj.requiredString("conversationId")
        if (convId == null) {
            malformed += "message[$index] (missing conversationId)"
            return@forEachIndexed
        }
        if (convId in badConversations) return@forEachIndexed
        if (!conversations.containsKey(convId)) {
            badConversations += convId
            malformed += "$convId (message references unknown conversation)"
            return@forEachIndexed
        }
        val id = obj.requiredString("id")
        if (id == null) {
            markConversationBad(convId, "message[$index] missing id", badConversations, malformed)
            return@forEachIndexed
        }
        val roleRaw = obj.requiredString("role")
        val role = roleRaw?.uppercase()?.let { runCatching { MessageRole.valueOf(it) }.getOrNull() }
        if (role == null) {
            markConversationBad(convId, "message $id has invalid role", badConversations, malformed)
            return@forEachIndexed
        }
        val statusRaw = obj.requiredString("status")
        val status = statusRaw?.uppercase()?.let { runCatching { MessageStatus.valueOf(it) }.getOrNull() }
        if (status == null) {
            markConversationBad(convId, "message $id has invalid status", badConversations, malformed)
            return@forEachIndexed
        }
        val content = obj.stringOrNull("content")
        if (content == null) {
            markConversationBad(convId, "message $id missing content", badConversations, malformed)
            return@forEachIndexed
        }
        val sequence = obj.longOrNull("sequence")?.takeIf { it >= 0L }
        if (sequence == null) {
            markConversationBad(convId, "message $id missing sequence", badConversations, malformed)
            return@forEachIndexed
        }
        val createdAt = obj.longOrNull("createdAtMillis")?.takeIf { it > 0L }
        if (createdAt == null) {
            markConversationBad(convId, "message $id missing createdAtMillis", badConversations, malformed)
            return@forEachIndexed
        }
        val tokenCount = obj.intOrNull("tokenCount") ?: 0
        if (tokenCount < 0) {
            markConversationBad(convId, "message $id has negative tokenCount", badConversations, malformed)
            return@forEachIndexed
        }
        val ids = seenIdsByConversation.getOrPut(convId) { mutableSetOf() }
        if (!ids.add(id)) {
            markConversationBad(convId, "duplicate message id $id", badConversations, malformed)
            return@forEachIndexed
        }
        val sequences = seenSequencesByConversation.getOrPut(convId) { mutableSetOf() }
        if (!sequences.add(sequence)) {
            markConversationBad(convId, "duplicate message sequence $sequence", badConversations, malformed)
            return@forEachIndexed
        }
        val restoredStatus = when (status) {
            MessageStatus.PENDING,
            MessageStatus.STREAMING,
            -> MessageStatus.CANCELLED
            else -> status
        }
        grouped.getOrPut(convId) { mutableListOf() } += MessageEntity(
            id = id,
            conversationId = convId,
            role = role,
            content = content,
            reasoning = obj.stringOrNull("reasoning")?.takeIf { it.isNotBlank() },
            status = restoredStatus,
            errorText = obj.stringOrNull("errorText")?.takeIf { it.isNotBlank() },
            tokenCount = tokenCount,
            modelId = obj.stringOrNull("modelId")?.takeIf { it.isNotBlank() },
            createdAtMillis = createdAt,
            sequence = sequence,
        )
    }
    return grouped.mapValues { (_, rows) -> rows.sortedWith(compareBy<MessageEntity> { it.sequence }.thenBy { it.createdAtMillis }) }
}

@Suppress("LongMethod")
private fun parseTools(
    root: JsonObject,
    conversations: Map<String, ConversationEntity>,
    badConversations: MutableSet<String>,
    malformed: MutableList<String>,
): Map<String, List<ToolExecutionEntity>> {
    val grouped = linkedMapOf<String, MutableList<ToolExecutionEntity>>()
    val seenIds = mutableSetOf<String>()
    root.arrayOrEmpty("toolExecutions").forEachIndexed { index, obj ->
        val convId = obj.requiredString("conversationId")
        if (convId == null) {
            malformed += "tool[$index] (missing conversationId)"
            return@forEachIndexed
        }
        if (convId in badConversations) return@forEachIndexed
        if (!conversations.containsKey(convId)) {
            badConversations += convId
            malformed += "$convId (tool references unknown conversation)"
            return@forEachIndexed
        }
        val id = obj.requiredString("id") ?: run {
            markConversationBad(convId, "tool[$index] missing id", badConversations, malformed)
            return@forEachIndexed
        }
        val toolName = obj.requiredString("toolName") ?: run {
            markConversationBad(convId, "tool $id missing toolName", badConversations, malformed)
            return@forEachIndexed
        }
        val argumentsJson = obj.stringOrNull("argumentsJson") ?: run {
            markConversationBad(convId, "tool $id missing argumentsJson", badConversations, malformed)
            return@forEachIndexed
        }
        val statusRaw = obj.requiredString("status")
        val parsedStatus = statusRaw?.uppercase()?.let {
            runCatching { ToolExecutionStatus.valueOf(it) }.getOrNull()
        } ?: run {
            markConversationBad(convId, "tool $id has invalid status", badConversations, malformed)
            return@forEachIndexed
        }
        val startedAt = obj.longOrNull("startedAtMillis") ?: 0L
        val finishedAt = obj.longOrNull("finishedAtMillis") ?: 0L
        if (startedAt < 0L || finishedAt < 0L) {
            markConversationBad(convId, "tool $id has negative timestamp", badConversations, malformed)
            return@forEachIndexed
        }
        if (!seenIds.add(id)) {
            markConversationBad(convId, "duplicate tool id $id", badConversations, malformed)
            return@forEachIndexed
        }
        grouped.getOrPut(convId) { mutableListOf() } += ToolExecutionEntity(
            id = id,
            conversationId = convId,
            messageId = obj.stringOrNull("messageId")?.takeIf { it.isNotBlank() },
            taskId = obj.stringOrNull("taskId")?.takeIf { it.isNotBlank() },
            toolName = toolName,
            providerCallId = obj.stringOrNull("providerCallId")?.takeIf { it.isNotBlank() },
            argumentsJson = argumentsJson,
            status = when (parsedStatus) {
                ToolExecutionStatus.PROPOSED,
                ToolExecutionStatus.AWAITING_APPROVAL,
                ToolExecutionStatus.APPROVED,
                ToolExecutionStatus.RUNNING,
                -> ToolExecutionStatus.CANCELLED
                else -> parsedStatus
            },
            resultText = obj.stringOrNull("resultText")?.takeIf { it.isNotBlank() },
            errorText = obj.stringOrNull("errorText")?.takeIf { it.isNotBlank() },
            requiresApproval = obj.boolOrDefault("requiresApproval", false),
            riskLevel = obj.stringOrNull("riskLevel") ?: "provider-managed",
            startedAtMillis = startedAt,
            finishedAtMillis = finishedAt,
        )
    }
    return grouped
}

private fun markConversationBad(
    convId: String,
    reason: String,
    badConversations: MutableSet<String>,
    malformed: MutableList<String>,
) {
    if (badConversations.add(convId)) {
        malformed += "$convId ($reason)"
    }
}

internal fun buildChatSnapshotJson(
    conversations: List<ConversationEntity>,
    messages: List<MessageEntity>,
    toolExecutions: List<ToolExecutionEntity>,
    tombstones: Map<String, Long>,
    accountEmail: String?,
): JsonObject = buildJsonObject {
    put("version", CHAT_SNAPSHOT_VERSION)
    put("exportedAtMillis", System.currentTimeMillis())
    normalizeAccountEmail(accountEmail)?.let { put("accountEmail", it) }
    put(
        "conversations",
        buildJsonArray {
            conversations.forEach { c ->
                add(
                    buildJsonObject {
                        put("id", c.id)
                        put("title", c.title)
                        put("projectId", c.projectId ?: "")
                        put("serverId", c.serverId ?: "")
                        put("workingDirectory", c.workingDirectory ?: "")
                        put("providerId", c.providerId)
                        put("modelId", c.modelId)
                        put("providerSessionId", c.providerSessionId ?: "")
                        put("promptTokens", c.promptTokens)
                        put("completionTokens", c.completionTokens)
                        put("createdAtMillis", c.createdAtMillis)
                        put("updatedAtMillis", c.updatedAtMillis)
                        put("isArchived", c.isArchived)
                    },
                )
            }
        },
    )
    put(
        "messages",
        buildJsonArray {
            messages.forEach { m ->
                add(
                    buildJsonObject {
                        put("id", m.id)
                        put("conversationId", m.conversationId)
                        put("role", m.role.name)
                        put("content", m.content)
                        m.reasoning?.let { put("reasoning", it) }
                        put("status", m.status.name)
                        m.errorText?.let { put("errorText", it) }
                        put("tokenCount", m.tokenCount)
                        m.modelId?.let { put("modelId", it) }
                        put("sequence", m.sequence)
                        put("createdAtMillis", m.createdAtMillis)
                    },
                )
            }
        },
    )
    put(
        "toolExecutions",
        buildJsonArray {
            toolExecutions.forEach { t ->
                add(
                    buildJsonObject {
                        put("id", t.id)
                        put("conversationId", t.conversationId)
                        put("messageId", t.messageId ?: "")
                        put("taskId", t.taskId ?: "")
                        put("toolName", t.toolName)
                        put("providerCallId", t.providerCallId ?: "")
                        put("argumentsJson", t.argumentsJson)
                        put("status", t.status.name)
                        put("resultText", t.resultText ?: "")
                        put("errorText", t.errorText ?: "")
                        put("requiresApproval", t.requiresApproval)
                        put("riskLevel", t.riskLevel)
                        put("startedAtMillis", t.startedAtMillis)
                        put("finishedAtMillis", t.finishedAtMillis)
                    },
                )
            }
        },
    )
    put(
        "tombstones",
        buildJsonArray {
            tombstones.forEach { (id, deletedAt) ->
                add(
                    buildJsonObject {
                        put("id", id)
                        put("deletedAtMillis", deletedAt)
                    },
                )
            }
        },
    )
}
