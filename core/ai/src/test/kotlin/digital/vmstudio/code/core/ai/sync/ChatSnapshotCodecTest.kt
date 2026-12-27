package digital.vmstudio.code.core.ai.sync

import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import digital.vmstudio.code.core.database.entity.ToolExecutionEntity
import digital.vmstudio.code.core.database.entity.ToolExecutionStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSnapshotCodecTest {

    private fun parse(text: String): ParsedChatSnapshot {
        val element = Json { isLenient = true }.parseToJsonElement(text)
        return parseChatSnapshot(element as JsonObject)
    }

    private fun conversationJson(id: String, valid: Boolean = true): String {
        val base = """{"id":"$id","title":"Chat $id","providerId":"omniroute","modelId":"m","createdAtMillis":1000,"updatedAtMillis":2000}"""
        if (valid) return base
        return """{"id":"$id","title":"Broken"}"""
    }

    private fun messageJson(
        id: String,
        conversationId: String,
        sequence: Long,
        status: String = "COMPLETE",
        extra: String = "",
    ): String =
        """{"id":"$id","conversationId":"$conversationId","role":"USER","content":"hello","status":"$status","sequence":$sequence,"createdAtMillis":1000}$extra"""

    private fun toolJson(id: String, conversationId: String, status: String = "SUCCEEDED"): String =
        """{"id":"$id","conversationId":"$conversationId","toolName":"read_file","argumentsJson":"{}","status":"$status","requiresApproval":false,"riskLevel":"low","startedAtMillis":1000,"finishedAtMillis":1500}"""

    @Test
    fun `account email is normalized and placeholder is rejected`() {
        assertEquals("user@gmail.com", normalizeAccountEmail("  User@Gmail.com "))
        assertNull(normalizeAccountEmail("google-user@vmstudio.digital"))
        assertNull(normalizeAccountEmail("not-an-email"))
        assertNull(normalizeAccountEmail(null))
    }

    @Test
    fun `drive backup file name is scoped per google account`() {
        val first = driveBackupFileName("first@gmail.com")
        val second = driveBackupFileName("second@gmail.com")
        assertFalse(first == second)
        assertFalse(first == LEGACY_DRIVE_BACKUP_FILE_NAME)
        assertEquals(first, driveBackupFileName("First@Gmail.com "))
        assertNull(accountStorageKey(null))
    }

    @Test
    fun `unsupported snapshot version is rejected as a whole`() {
        val parsed = parse("""{"version":99,"exportedAtMillis":1,"conversations":[]}""")
        assertTrue(parsed.isRejected)
        assertTrue(parsed.rejectedReason.orEmpty().contains("Unsupported"))
    }

    @Test
    fun `one malformed conversation does not block valid ones`() {
        val json = """{"version":3,"exportedAtMillis":5000,"conversations":[${conversationJson("good")},${conversationJson("bad", valid = false)}],""" +
            """"messages":[${messageJson("m1", "good", 1)}],""" +
            """"toolExecutions":[]}"""
        val parsed = parse(json)
        assertFalse(parsed.isRejected)
        assertEquals(1, parsed.conversations.size)
        assertEquals("good", parsed.conversations.first().id)
        assertEquals(1, parsed.messagesByConversation["good"]?.size)
        assertEquals(1, parsed.malformedConversations.size)
    }

    @Test
    fun `missing message fields mark only that conversation malformed`() {
        val messages = listOf(
            messageJson("m1", "a", 1),
            """{"id":"m2","conversationId":"a","role":"USER","content":"x","sequence":2,"createdAtMillis":1000}""",
            messageJson("m3", "b", 1),
        )
        val json = """{"version":3,"exportedAtMillis":5000,"conversations":[${conversationJson("a")},${conversationJson("b")}]""" +
            ""","messages":[${messages.joinToString(",")}],"toolExecutions":[]}"""
        val parsed = parse(json)
        assertEquals(1, parsed.conversations.size)
        assertEquals("b", parsed.conversations.first().id)
        assertEquals(1, parsed.malformedConversations.size)
        assertNull(parsed.messagesByConversation["a"])
        assertEquals(1, parsed.messagesByConversation["b"]?.size)
    }

    @Test
    fun `duplicate message sequence marks that conversation malformed`() {
        val json = """{"version":3,"exportedAtMillis":5000,"conversations":[${conversationJson("a")}],""" +
            """"messages":[${messageJson("m1", "a", 1)},${messageJson("m2", "a", 1)}],""" +
            """"toolExecutions":[]}"""
        val parsed = parse(json)
        assertTrue(parsed.conversations.isEmpty())
        assertEquals(1, parsed.malformedConversations.size)
    }

    @Test
    fun `in flight messages become cancelled and running tools cannot resume`() {
        val json = """{"version":3,"exportedAtMillis":5000,"conversations":[${conversationJson("a")}],""" +
            """"messages":[${messageJson("m1", "a", 1, status = "STREAMING")}],""" +
            """"toolExecutions":[${toolJson("t1", "a", status = "RUNNING")}]}"""
        val parsed = parse(json)
        val message = parsed.messagesByConversation["a"]?.single()
        val tool = parsed.toolsByConversation["a"]?.single()
        assertEquals(MessageStatus.CANCELLED, message?.status)
        assertEquals(ToolExecutionStatus.CANCELLED, tool?.status)
    }

    @Test
    fun `exported snapshot carries account and version and round trips`() {
        val conversation = ConversationEntity(
            id = "c1",
            projectId = null,
            title = "Chat",
            providerId = "omniroute",
            modelId = "m",
            createdAtMillis = 1000L,
            updatedAtMillis = 2000L,
        )
        val message = MessageEntity(
            id = "m1",
            conversationId = "c1",
            role = MessageRole.USER,
            content = "hello",
            status = MessageStatus.COMPLETE,
            createdAtMillis = 1000L,
            sequence = 1L,
        )
        val tool = ToolExecutionEntity(
            id = "t1",
            conversationId = "c1",
            messageId = null,
            toolName = "read_file",
            argumentsJson = "{}",
            status = ToolExecutionStatus.SUCCEEDED,
            requiresApproval = false,
            riskLevel = "low",
            startedAtMillis = 1000L,
        )
        val exported = buildChatSnapshotJson(
            conversations = listOf(conversation),
            messages = listOf(message),
            toolExecutions = listOf(tool),
            tombstones = mapOf("deleted" to 1234L),
            accountEmail = "User@Gmail.com",
        )
        val parsed = parseChatSnapshot(exported)
        assertFalse(parsed.isRejected)
        assertEquals(CHAT_SNAPSHOT_VERSION, parsed.version)
        assertEquals("user@gmail.com", parsed.accountEmail)
        assertEquals(1, parsed.conversations.size)
        assertEquals(1, parsed.messagesByConversation["c1"]?.size)
        assertEquals(1, parsed.toolsByConversation["c1"]?.size)
        assertEquals(1234L, parsed.tombstones["deleted"])
    }
}
