package digital.vmstudio.code.core.project

import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun validChatMessages(chatId: String, messages: JsonArray): Boolean {
    val ids = HashSet<String>()
    val sequences = HashSet<Long>()
    return messages.all { element ->
        val row = element as? JsonObject ?: return@all false
        val id = row.text("id") ?: return@all false
        val sequence = (row["sequence"] as? JsonPrimitive)?.longOrNull ?: return@all false
        id.isNotBlank() && ids.add(id) && sequence >= 0 && sequences.add(sequence) &&
            row.text("conversationId") == chatId && row.text("content") != null &&
            MessageRole.entries.any { it.name == row.text("role") } &&
            MessageStatus.entries.any { it.name == row.text("status") } &&
            (row["createdAtMillis"] as? JsonPrimitive)?.longOrNull != null
    }
}
