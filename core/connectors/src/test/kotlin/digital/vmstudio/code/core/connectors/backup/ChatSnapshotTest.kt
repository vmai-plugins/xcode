package digital.vmstudio.code.core.connectors.backup

import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ChatSnapshotTest {
    private val conversation = ConversationEntity(
        "chat-1", null, "Build X-Codes", "omniroute", "provider-session", "server-1",
        "D:\\Dev\\x-codes", "model", 100, 200, workspaceBranch = "codex/test",
    )
    private val message = MessageEntity(
        "message-1", "chat-1", MessageRole.USER, "Keep quotes ' and Unicode नमस्ते",
        createdAtMillis = 100, sequence = 1,
    )

    @Test fun backupRoundTripPreservesHistoryAndWorkspace() {
        val saved = snapshot(conversation, listOf(message))
        val encoded = snapshotJson.encodeToString(saved)
        val decoded = snapshotJson.decodeFromString<ChatSnapshot>(encoded)
        decoded.validate()
        assertEquals(saved, decoded)
        val restored = decoded.entity(restoredId(saved), saved.title, null)
        assertEquals(conversation.workingDirectory, restored.workingDirectory)
        assertEquals(conversation.workspaceBranch, restored.workspaceBranch)
        assertNull(restored.providerSessionId)
        assertNull(restored.serverId)
        assertNull(restored.projectId)
        assertEquals(message.content, decoded.messages.single().entity(restored.id).content)
    }

    @Test fun repeatedRestoreIsStableAndConflictingTextCreatesSeparateCopy() {
        val saved = snapshot(conversation, listOf(message))
        val same = snapshotJson.decodeFromString<ChatSnapshot>(snapshotJson.encodeToString(saved))
        assertEquals(restoredId(saved), restoredId(same))
        val conflict = saved.copy(messages = listOf(saved.messages.single().copy(content = "different")))
        assertNotEquals(restoredId(saved), restoredId(conflict))
        assertNotEquals(restoredMessageId(restoredId(saved), message.id),
            restoredMessageId(restoredId(conflict), message.id))
    }

    @Test fun interruptedMessagesDoNotRestoreAsRunning() {
        val saved = snapshot(conversation, listOf(message.copy(status = MessageStatus.STREAMING)))
        assertEquals(MessageStatus.CANCELLED, saved.messages.single().entity("restore").status)
    }

    @Test fun backupNameContainsStableIdentityTimestampAndChecksum() {
        val saved = snapshot(conversation, listOf(message))
        val body = snapshotJson.encodeToString(saved)
        val name = fileName(saved, body)
        val parsed = requireNotNull(parseSnapshotName(name))
        assertEquals(snapshotHash(saved.id).take(32) + "-" + snapshotHash(saved.deviceId).take(16), parsed.first)
        assertEquals("0000000000000000200", parsed.second)
        assertNotEquals(name, fileName(saved, body + " "))
        assertNull(parseSnapshotName("../chat.json"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unsupportedSchemaCannotBeRestored() {
        snapshot(conversation, listOf(message)).copy(schema = 9).validate()
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateMessagesCannotBeRestored() {
        snapshot(conversation, listOf(message, message)).validate()
    }
}
