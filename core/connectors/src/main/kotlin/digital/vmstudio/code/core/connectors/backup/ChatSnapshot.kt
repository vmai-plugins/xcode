package digital.vmstudio.code.core.connectors.backup

import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class SavedMessage(
    val id: String, val role: String, val content: String, val reasoning: String?,
    val status: String, val error: String?, val tokens: Int, val model: String?,
    val created: Long, val sequence: Long,
) {
    fun entity(chatId: String, idOverride: String = id) = MessageEntity(
        idOverride, chatId, MessageRole.valueOf(role), content, reasoning,
        when (MessageStatus.valueOf(status)) {
            MessageStatus.PENDING, MessageStatus.STREAMING -> MessageStatus.CANCELLED
            else -> MessageStatus.valueOf(status)
        }, error, tokens, model, created, sequence,
    )
}

@Serializable
internal data class ChatSnapshot(
    val schema: Int = 1,
    val id: String, val title: String, val provider: String, val model: String,
    val directory: String?, val branch: String?, val serverId: String?,
    val created: Long, val updated: Long, val promptTokens: Long, val completionTokens: Long,
    val archived: Boolean, val messages: List<SavedMessage>,
    val deviceId: String = "",
) {
    fun validate() {
        require(schema == 1 && id.isNotBlank() && id.length <= 200)
        require(messages.size <= 20_000 && messages.map { it.id }.distinct().size == messages.size)
        require(created >= 0 && updated >= 0)
        messages.forEach {
            require(it.id.isNotBlank() && it.id.length <= 200)
            MessageRole.valueOf(it.role)
            MessageStatus.valueOf(it.status)
        }
    }

    fun entity(newId: String, titleOverride: String, knownServer: String?) = ConversationEntity(
        id = newId, projectId = null, title = titleOverride, providerId = provider,
        providerSessionId = null, serverId = knownServer, workingDirectory = directory,
        modelId = model, createdAtMillis = created, updatedAtMillis = updated,
        promptTokens = promptTokens, completionTokens = completionTokens,
        isArchived = archived, workspaceBranch = branch,
    )
}

internal val snapshotJson = Json { ignoreUnknownKeys = true }

internal fun snapshot(chat: ConversationEntity, messages: List<MessageEntity>, deviceId: String = "") = ChatSnapshot(
    id = chat.id, title = chat.title, provider = chat.providerId, model = chat.modelId,
    directory = chat.workingDirectory, branch = chat.workspaceBranch, serverId = chat.serverId,
    created = chat.createdAtMillis, updated = chat.updatedAtMillis,
    promptTokens = chat.promptTokens, completionTokens = chat.completionTokens, archived = chat.isArchived,
    deviceId = deviceId,
    messages = messages.map {
        SavedMessage(it.id, it.role.name, it.content, it.reasoning, it.status.name, it.errorText,
            it.tokenCount, it.modelId, it.createdAtMillis, it.sequence)
    },
)

internal fun snapshotHash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

internal fun restoredId(snapshot: ChatSnapshot): String =
    "drive-" + snapshotHash(snapshotJson.encodeToString(snapshot)).take(48)

internal fun restoredMessageId(chat: String, message: String): String =
    "drive-" + snapshotHash(chat + "\u0000" + message)

internal fun fileName(snapshot: ChatSnapshot, text: String): String =
    "chat-${snapshotHash(snapshot.id).take(32)}-${snapshotHash(snapshot.deviceId).take(16)}-${snapshot.updated.toString().padStart(19, '0')}-${snapshotHash(text)}.json"

internal fun parseSnapshotName(name: String): Pair<String, String>? =
    Regex("^chat-([a-f0-9]{32}-[a-f0-9]{16})-([0-9]{19})-[a-f0-9]{64}\\.json$")
        .matchEntire(name)?.let { it.groupValues[1] to it.groupValues[2] }
