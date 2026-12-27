package digital.vmstudio.code.core.ai.sync

import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import digital.vmstudio.code.core.database.entity.ToolExecutionEntity
import digital.vmstudio.code.core.database.entity.ToolExecutionStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSnapshotCodecTest {

    private fun parse(text: String): ParsedChatSnapshot =
        parseChatSnapshot(Json { isLenient = true }.parseToJsonElement(text).jsonObject)

    private fun conversationJson(id: String, updatedAt: Long = 2_000L): String =
        """{"id":"$id","title":"Chat","projectId":"","serverId":"","workingDirectory":"",""" +
            """"providerId":"omniroute","modelId":"m","providerSessionId":"","promptTokens":1,""" +
            """"completionTokens":2,"createdAtMillis":1000,"updatedAtMillis":$updatedAt,""" +
            """"isArchived":false}"""

    private fun messageJson(
        id: String,
        conversationId: String,
        sequence: Long,
        status: String = "COMPLETE",
    ): String =
        """{"id":"$id","conversationId":"$conversationId","role":"USER","content":"hello",""" +
            """"status":"$status","tokenCount":0,"sequence":$sequence,"createdAtMillis":1000}"""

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
        assertNotNull(accountStorageKey("first@gmail.com"))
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
        val json = """{"version":3,"exportedAtMillis":5000,"accountEmail":"User@Gmail.com",""" +
            """"conversations":[${conversationJson("good")},""" +
            """{"id":"bad","title":"Broken","providerId":"omniroute","modelId":"m",""" +
            """"createdAtMillis":1000,"updatedAtMillis":2000}],""" +
            """"messages":[${messageJson("m1", "good", 1)},${messageJson("m2", "good", 2)},""" +
            """{"id":"mx","conversationId":"bad","role":"NOT_A_ROLE","content":"x",""" +
            """"status":"COMPLETE","sequence":1,"createdAtMillis":1000}],""" +
            """"toolExecutions":[]}"""
        val parsed = parse(json)
        assertFalse(parsed.isRejected)
        assertEquals("user@gmail.com", parsed.accountEmail)
        assertEquals(1, parsed.conversations.size)
        assertEquals("good", parsed.conversations.first().id)
        assertEquals(2, parsed.messagesByConversation["good"]?.size)
        assertEquals(1, parsed.malformedConversations.size)
        assertTrue(parsed.malformedConversations.first().startsWith("bad"))
    }

    @Test
    fun `missing message fields mark only that conversation malformed`() {
        val json = """{"version":3,"exportedAtMillis":5000,"conversations":[""" +
            """${conversationJson("a")},${conversationJson("b")}],""" +
            """"messages":[${messageJson("m1", "a", 1)},""" +
            """{"id":"m2","conversationId":"a","role":"USER","content":"x",""" +
            """"sequence":2,"createdAtMillis":1000},""" +
            """${messageJson("m3", "b", 1)}],"toolExecutions":[]}"""
        val parsed = parse(json)
        assertEquals(1, parsed.conversations.size)
        assertEquals("b", parsed.conversations.first().id)
        assertEquals(1, parsed.malformedConversations.size)
        assertTrue(parsed.messagesByConversation["a"].isNullOrEmpty())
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
            """"messages":[${messageJson("m1", "a", 1, "STREAMING")}],""" +
            """"toolExecutions":[{"id":"t1","conversationId":"a","toolName":"run_command",""" +
            """"argumentsJson":"{}","status":"RUNNING","requiresApproval":true,"riskLevel":"high",""" +
            """"startedAtMillis":1000,"finishedAtMillis":0}]}"""
        val parsed = parse(json)
        val message = parsed.messagesByConversation["a"]?.single()
        val tool = parsed.toolsByConversation["a"]?.single()
        assertEquals(MessageStatus.CANCELLED, message?.status)
        assertEquals(ToolExecutionStatus.CANCELLED, tool?.status)
        assertFalse(tool?.status == ToolExecutionStatus.RUNNING)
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
            finishedAtMillis = 1500L,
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
