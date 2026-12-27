package digital.vmstudio.code.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import digital.vmstudio.code.core.database.entity.AgentTaskEntity
import digital.vmstudio.code.core.database.entity.AgentTaskStatus
import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageStatus
import digital.vmstudio.code.core.database.entity.ToolExecutionEntity
import digital.vmstudio.code.core.database.entity.ToolExecutionStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {

    @Query("SELECT * FROM conversation WHERE isArchived = 0 ORDER BY updatedAtMillis DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    /** Every conversation including archived ones; used only by cloud backup. */
    @Query("SELECT * FROM conversation ORDER BY updatedAtMillis DESC")
    suspend fun snapshotAllConversations(): List<ConversationEntity>

    @Query(
        "SELECT * FROM conversation WHERE projectId = :projectId AND isArchived = 0 ORDER BY updatedAtMillis DESC",
    )
    fun observeForProject(projectId: String): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversation WHERE id = :id")
    fun observeById(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversation WHERE id = :id")
    suspend fun getById(id: String): ConversationEntity?

    @Upsert
    suspend fun upsert(conversation: ConversationEntity)

    @Query("SELECT * FROM message WHERE conversationId = :id")
    suspend fun snapshotMessages(id: String): List<MessageEntity>

    @androidx.room.Insert
    suspend fun insertRestored(messages: List<MessageEntity>)

    /** Without revisions only accept additive changes. A foreign ID collision aborts the transaction. */
    @Transaction
    suspend fun restoreSnapshot(expected: ConversationEntity?, chat: ConversationEntity, rows: List<MessageEntity>): Boolean {
        if (getById(chat.id) != expected || rows.any { it.conversationId != chat.id }) return false
        val additions = rows.associateByTo(mutableMapOf()) { it.id }
        if (additions.size != rows.size) return false
        for (local in snapshotMessages(chat.id)) {
            if (additions.remove(local.id) != local) return false
        }
        upsert(chat)
        insertRestored(additions.values.toList())
        return true
    }

    @Query("SELECT COUNT(*) FROM project WHERE id = :projectId")
    suspend fun projectCount(projectId: String): Int

    @Query("UPDATE conversation SET projectId = :projectId WHERE id = :id")
    suspend fun assignProject(id: String, projectId: String)

    @Query("SELECT conversationId FROM message WHERE id = :id")
    suspend fun messageOwnerConversationId(id: String): String?

    @Query("SELECT * FROM tool_execution WHERE id = :id")
    suspend fun toolExecutionById(id: String): ToolExecutionEntity?

    @Upsert
    suspend fun upsertMessage(message: MessageEntity)

    @Upsert
    suspend fun upsertToolExecution(execution: ToolExecutionEntity)

    /**
     * Atomically persists one restored conversation together with its messages and
     * tool executions. Local-only messages are preserved and moved after the remote
     * rows when a newer remote copy replaces shared rows. Returns the number of
     * message rows changed, or -1 when the payload is rejected.
     */
    @Suppress("LongMethod")
    @Transaction
    suspend fun mergeRestoredConversation(
        chat: ConversationEntity,
        remoteMessages: List<MessageEntity>,
        remoteTools: List<ToolExecutionEntity>,
        replaceExistingMessages: Boolean,
    ): Int {
        if (remoteMessages.any { it.conversationId != chat.id }) return -1
        if (remoteTools.any { it.conversationId != chat.id }) return -1
        val localMessages = snapshotMessages(chat.id).associateBy { it.id }
        upsert(chat)
        var changed = 0
        val remoteIds = remoteMessages.mapTo(mutableSetOf()) { it.id }
        val remoteMaxSeq = remoteMessages.maxOfOrNull { it.sequence } ?: 0L
        if (replaceExistingMessages && remoteMessages.isNotEmpty()) {
            var bump = remoteMaxSeq
            localMessages.values
                .filter { it.id !in remoteIds }
                .sortedWith(compareBy<MessageEntity> { it.sequence }.thenBy { it.createdAtMillis }.thenBy { it.id })
                .forEach { localOnly ->
                    bump += 1
                    if (localOnly.sequence <= remoteMaxSeq) {
                        upsertMessage(localOnly.copy(sequence = bump))
                        changed++
                    }
                }
        }
        for (remote in remoteMessages) {
            val local = localMessages[remote.id]
            if (local == null) {
                if (messageOwnerConversationId(remote.id) == null) {
                    upsertMessage(remote)
                    changed++
                }
                continue
            }
            val localInFlight = local.status == MessageStatus.PENDING || local.status == MessageStatus.STREAMING
            if (replaceExistingMessages && local != remote && !localInFlight) {
                upsertMessage(remote)
                changed++
            }
        }
        for (tool in remoteTools) {
            val existing = toolExecutionById(tool.id)
            if (existing == null || existing == tool) continue
            if (existing.conversationId != chat.id) continue
            upsertToolExecution(tool)
        }
        return changed
    }

    @Query(
        "UPDATE conversation SET providerSessionId = :sessionId, updatedAtMillis = :timestamp WHERE id = :id",
    )
    suspend fun updateProviderSession(id: String, sessionId: String?, timestamp: Long)

    @Query(
        "UPDATE conversation SET modelId = :modelId, updatedAtMillis = :timestamp WHERE id = :id",
    )
    suspend fun updateModel(id: String, modelId: String, timestamp: Long)

    @Query("DELETE FROM conversation WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query(
        """
        UPDATE conversation
        SET promptTokens = promptTokens + :prompt,
            completionTokens = completionTokens + :completion,
            updatedAtMillis = :timestamp
        WHERE id = :id
        """,
    )
    suspend fun addTokenUsage(id: String, prompt: Long, completion: Long, timestamp: Long)
}

@Dao
interface MessageDao {

    @Query("SELECT * FROM message WHERE conversationId = :conversationId ORDER BY sequence ASC, createdAtMillis ASC, id ASC")
    fun observeForConversation(conversationId: String): Flow<List<MessageEntity>>

    /**
     * Most recent messages, oldest-first once reversed. Used by the context engine,
     * which must not load an entire long conversation into memory.
     */
    @Query(
        "SELECT * FROM message WHERE conversationId = :conversationId ORDER BY sequence DESC, createdAtMillis DESC, id DESC LIMIT :limit",
    )
    suspend fun recent(conversationId: String, limit: Int): List<MessageEntity>

    @Query("SELECT COALESCE(MAX(sequence), 0) FROM message WHERE conversationId = :conversationId")
    suspend fun maxSequence(conversationId: String): Long

    @Upsert
    suspend fun upsert(message: MessageEntity)

    /**
     * Assigns the next sequence number and inserts in one transaction.
     *
     * [maxSequence] followed by a separate [upsert] would race under concurrent
     * writers to the same conversation: two callers could read the same max before
     * either writes, and both assign the same sequence, breaking the monotonic,
     * deterministic ordering messages otherwise rely on (several messages can share
     * a millisecond, so timestamp order alone is not enough).
     */
    @Transaction
    suspend fun insertWithNextSequence(message: MessageEntity) {
        val nextSeq = if (message.sequence > 0) message.sequence else maxSequence(message.conversationId) + 1
        upsert(message.copy(sequence = nextSeq))
    }

    @Query("DELETE FROM message WHERE id = :id")
    suspend fun deleteById(id: String)

    /**
     * Recovers from a process death mid-stream: a message left STREAMING can never
     * resume, so it is marked failed rather than shown as perpetually in-flight.
     */
    @Query(
        "UPDATE message SET status = :failed, errorText = :reason WHERE status IN (:stuck)",
    )
    suspend fun failInterrupted(
        stuck: List<MessageStatus> = listOf(MessageStatus.PENDING, MessageStatus.STREAMING),
        failed: MessageStatus = MessageStatus.FAILED,
        reason: String = "Interrupted before the response completed",
    )
}

@Dao
interface ToolExecutionDao {

    @Query("SELECT * FROM tool_execution WHERE conversationId = :conversationId ORDER BY startedAtMillis ASC")
    fun observeForConversation(conversationId: String): Flow<List<ToolExecutionEntity>>

    /** Every tool execution across conversations; used only by cloud backup. */
    @Query("SELECT * FROM tool_execution ORDER BY startedAtMillis ASC")
    suspend fun snapshotAll(): List<ToolExecutionEntity>

    @Query("SELECT * FROM tool_execution WHERE id = :id")
    suspend fun getById(id: String): ToolExecutionEntity?

    @Upsert
    suspend fun upsert(execution: ToolExecutionEntity)

    @Query(
        """
        UPDATE tool_execution
        SET status = :status, resultText = :result, errorText = :error, finishedAtMillis = :timestamp
        WHERE id = :id
        """,
    )
    suspend fun finish(
        id: String,
        status: ToolExecutionStatus,
        result: String?,
        error: String?,
        timestamp: Long,
    )

    @Query(
        "UPDATE tool_execution SET status = :cancelled WHERE status IN (:unfinished)",
    )
    suspend fun cancelInterrupted(
        unfinished: List<ToolExecutionStatus> = listOf(
            ToolExecutionStatus.RUNNING,
            ToolExecutionStatus.AWAITING_APPROVAL,
            ToolExecutionStatus.APPROVED,
        ),
        cancelled: ToolExecutionStatus = ToolExecutionStatus.CANCELLED,
    )
}

@Dao
interface AgentTaskDao {

    @Query("SELECT * FROM agent_task ORDER BY updatedAtMillis DESC")
    fun observeAll(): Flow<List<AgentTaskEntity>>

    @Query("SELECT * FROM agent_task WHERE projectId = :projectId ORDER BY updatedAtMillis DESC")
    fun observeForProject(projectId: String): Flow<List<AgentTaskEntity>>

    @Query("SELECT * FROM agent_task WHERE status IN (:statuses) ORDER BY updatedAtMillis DESC")
    fun observeByStatus(statuses: List<AgentTaskStatus>): Flow<List<AgentTaskEntity>>

    @Query("SELECT * FROM agent_task WHERE id = :id")
    fun observeById(id: String): Flow<AgentTaskEntity?>

    @Query("SELECT * FROM agent_task WHERE id = :id")
    suspend fun getById(id: String): AgentTaskEntity?

    @Upsert
    suspend fun upsert(task: AgentTaskEntity)

    @Query("UPDATE agent_task SET status = :status, updatedAtMillis = :timestamp WHERE id = :id")
    suspend fun updateStatus(id: String, status: AgentTaskStatus, timestamp: Long)

    @Query("DELETE FROM agent_task WHERE id = :id")
    suspend fun deleteById(id: String)

    /**
     * Called at startup: a task cannot survive process death mid-run, so anything
     * still marked in-flight is reconciled to FAILED with an explicit reason rather
     * than left misleading the user.
     */
    @Transaction
    suspend fun reconcileInterrupted(timestamp: Long) {
        val interrupted = listOf(
            AgentTaskStatus.PLANNING,
            AgentTaskStatus.RUNNING,
            AgentTaskStatus.WAITING_APPROVAL,
            AgentTaskStatus.TESTING,
        )
        markInterrupted(interrupted, AgentTaskStatus.FAILED, timestamp)
    }

    @Query(
        """
        UPDATE agent_task
        SET status = :failed,
            errorText = 'Interrupted: the app stopped before the task finished',
            updatedAtMillis = :timestamp
        WHERE status IN (:statuses)
        """,
    )
    suspend fun markInterrupted(
        statuses: List<AgentTaskStatus>,
        failed: AgentTaskStatus,
        timestamp: Long,
    )
}
