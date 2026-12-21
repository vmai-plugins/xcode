package digital.vmstudio.code.core.ai.sync

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.dao.ConversationDao
import digital.vmstudio.code.core.database.dao.MessageDao
import digital.vmstudio.code.core.database.dao.ToolExecutionDao
import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import digital.vmstudio.code.core.database.entity.ToolExecutionEntity
import digital.vmstudio.code.core.database.entity.ToolExecutionStatus
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.store.HubCredentialManager
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class ChatSyncSummary(
    val conversationsCount: Int,
    val messagesCount: Int,
    val syncedToXBrain: Boolean,
    val syncedToGoogleDrive: Boolean,
    val detail: String,
)

/** A remote conversation replaces the local copy only when it is strictly newer. */
internal fun shouldApplyRemoteConversation(localUpdatedAtMillis: Long?, remoteUpdatedAtMillis: Long): Boolean =
    localUpdatedAtMillis == null || remoteUpdatedAtMillis > localUpdatedAtMillis

/** A tombstone deletes a conversation unless the conversation changed after the deletion. */
internal fun isDeletedByTombstone(tombstoneDeletedAtMillis: Long?, conversationUpdatedAtMillis: Long): Boolean =
    tombstoneDeletedAtMillis != null && tombstoneDeletedAtMillis >= conversationUpdatedAtMillis

/**
 * Backs up and restores the full X-Codes chat history (conversations, messages
 * with reasoning/errors, tool executions, and deletion tombstones) to:
 * 1. X-Brain Hub REST (`/wp-json/xcodes/v1/chat-history/backup` & `/restore`), which also mirrors to Google Drive on the server.
 * 2. Directly to Google Drive (`X-Codes Backups/xcodes-chat-history-v1.json`) when a Google Drive OAuth token is stored on-device.
 *
 * Sync is automatic (ChatGPT/Codex style): [scheduleAutoBackup] runs after every
 * local mutation, [startAutoSyncObserver] restores on startup/connection, and
 * every backup first pulls and merges the cloud snapshot so one device never
 * overwrites another device's newer chats with its stale local copy.
 */
@Singleton
class ChatHistorySyncService @Inject constructor(
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val toolExecutionDao: ToolExecutionDao,
    private val preferencesRepository: UserPreferencesRepository,
    private val hubCredentialManager: HubCredentialManager,
    private val credentialStore: SecureCredentialStore,
    private val httpClient: VmHttpClient,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val rawClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val syncScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var pendingBackupJob: Job? = null
    @Volatile private var hasAutoRestoredThisSession = false

    private val tombstonePrefs by lazy { context.getSharedPreferences(TOMBSTONE_PREFS, Context.MODE_PRIVATE) }

    /**
     * Starts automatic background cloud sync like ChatGPT/Codex:
     * - Restores cloud chat history automatically on startup or as soon as X-Brain / Google Drive is connected.
     */
    fun startAutoSyncObserver() {
        syncScope.launch {
            preferencesRepository.preferences
                .map { it.hubApiKeyCredentialId to it.googleDriveTokenCredentialId }
                .distinctUntilChanged()
                .collect { (hubId, driveId) ->
                    if ((!hubId.isNullOrBlank() || !driveId.isNullOrBlank()) && !hasAutoRestoredThisSession) {
                        val res = restoreNow()
                        if (res is VmResult.Success) {
                            hasAutoRestoredThisSession = true
                        }
                    }
                }
        }
    }

    /**
     * Schedules a silent, debounced background cloud backup after any chat change.
     */
    fun scheduleAutoBackup() {
        pendingBackupJob?.cancel()
        pendingBackupJob = syncScope.launch {
            delay(BACKUP_DEBOUNCE_MILLIS)
            runCatching { backupNow() }
        }
    }

    /** Runs any pending debounced backup immediately (e.g. when the app backgrounds). */
    fun flushPendingBackup() {
        if (pendingBackupJob?.isActive != true) return
        pendingBackupJob?.cancel()
        pendingBackupJob = syncScope.launch { runCatching { backupNow() } }
    }

    /**
     * Remembers that [conversationId] was deleted locally so the deletion is
     * carried to other devices instead of the chat resurrecting from the cloud.
     * Called from the repository's cloud-sync hook before the local row goes.
     */
    fun recordTombstone(conversationId: String) {
        if (conversationId.isBlank()) return
        val tombstones = loadTombstones().toMutableMap()
        tombstones[conversationId] = System.currentTimeMillis()
        saveTombstones(tombstones)
    }

    /** Never throws: a sync failure is reported as [VmResult.Failure], never a crash. */
    suspend fun backupNow(): VmResult<ChatSyncSummary> = try {
        backupNowInternal()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        VmLog.w(LogCategory.AI, TAG, "Chat backup failed unexpectedly: ${t.message}")
        VmResult.Failure(VmError.Network(summary = "Chat history backup failed", reason = t.message))
    }

    private suspend fun backupNowInternal(): VmResult<ChatSyncSummary> = withContext(ioDispatcher) {
        val prefs = preferencesRepository.preferences.first()

        // Pull-and-merge first: never overwrite the cloud snapshot with a stale
        // local copy that is missing chats another device has already backed up.
        val remote = downloadSnapshot(prefs)
        if (remote.snapshot != null) {
            runCatching { applySnapshot(remote.snapshot) }
                .onFailure { VmLog.w(LogCategory.AI, TAG, "Pre-backup merge failed: ${it.message}") }
        }

        val conversations = conversationDao.snapshotAllConversations()
        val tombstones = pruneTombstones(loadTombstones())
        if (conversations.isEmpty() && tombstones.isEmpty()) {
            // Never overwrite a good cloud backup with an empty local snapshot.
            return@withContext VmResult.Success(
                ChatSyncSummary(0, 0, false, false, "No chats to back up yet; cloud snapshot left untouched."),
            )
        }

        val allMessages = mutableListOf<MessageEntity>()
        for (conv in conversations) {
            allMessages += conversationDao.snapshotMessages(conv.id)
        }
        val allTools = toolExecutionDao.snapshotAll()
            .filter { tool -> conversations.any { it.id == tool.conversationId } }

        val snapshotJson = serializeSnapshot(conversations, allMessages, allTools, tombstones).toString()

        var xBrainOk = false
        var xBrainErr: String? = null
        val hubKey = readHubKey(prefs)
        if (!hubKey.isNullOrBlank()) {
            val base = normalizeHubBase(prefs.hubBaseUrl)
            val req = Request.Builder()
                .url("$base/chat-history/backup")
                .header("X-VMPJ-Key", hubKey)
                .header("Authorization", "Bearer $hubKey")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(snapshotJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            when (val res = httpClient.execute(req)) {
                is VmResult.Success -> {
                    xBrainOk = true
                    val serverDriveId = runCatching { JSONObject(res.value).optString("google_drive_file_id") }.getOrNull()
                    if (!serverDriveId.isNullOrBlank()) {
                        return@withContext VmResult.Success(
                            ChatSyncSummary(
                                conversationsCount = conversations.size,
                                messagesCount = allMessages.size,
                                syncedToXBrain = true,
                                syncedToGoogleDrive = true,
                                detail = "Synced ${conversations.size} chats (${allMessages.size} messages) to X-Brain & Google Drive.",
                            ),
                        )
                    }
                }
                is VmResult.Failure -> xBrainErr = res.error.summary
            }
        }

        var driveOk = false
        var driveErr: String? = null
        val driveToken = readGoogleDriveToken(prefs)
        if (!driveToken.isNullOrBlank()) {
            uploadToGoogleDrive(driveToken, snapshotJson).fold(
                onSuccess = { driveOk = true },
                onFailure = { driveErr = it.message },
            )
        }

        if (!xBrainOk && !driveOk) {
            val reason = listOfNotNull(xBrainErr, driveErr).joinToString("; ")
                .ifBlank { "Connect X-Brain Hub or Google Drive in Settings > Connectors first." }
            return@withContext VmResult.Failure(
                VmError.Network(summary = "Chat history backup failed", reason = reason),
            )
        }

        val targets = buildList {
            if (xBrainOk) add("X-Brain")
            if (driveOk) add("Google Drive")
        }.joinToString(" & ")

        VmResult.Success(
            ChatSyncSummary(
                conversationsCount = conversations.size,
                messagesCount = allMessages.size,
                syncedToXBrain = xBrainOk,
                syncedToGoogleDrive = driveOk,
                detail = "Synced ${conversations.size} chats (${allMessages.size} messages) to $targets.",
            ),
        )
    }

    /** Never throws: a sync failure is reported as [VmResult.Failure], never a crash. */
    suspend fun restoreNow(): VmResult<ChatSyncSummary> = try {
        restoreNowInternal()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        VmLog.w(LogCategory.AI, TAG, "Chat restore failed unexpectedly: ${t.message}")
        VmResult.Failure(VmError.Network(summary = "Chat history restore failed", reason = t.message))
    }

    private suspend fun restoreNowInternal(): VmResult<ChatSyncSummary> = withContext(ioDispatcher) {
        val prefs = preferencesRepository.preferences.first()
        val remote = downloadSnapshot(prefs)
        val snapshot = remote.snapshot ?: return@withContext VmResult.Failure(
            VmError.Network(
                summary = "No cloud chat backup found",
                reason = remote.error ?: "Back up your chats first or connect X-Brain / Google Drive.",
            ),
        )

        val restored = applySnapshot(snapshot)
        VmResult.Success(
            ChatSyncSummary(
                conversationsCount = restored.first,
                messagesCount = restored.second,
                syncedToXBrain = remote.source == "X-Brain",
                syncedToGoogleDrive = remote.source == "Google Drive",
                detail = "Restored ${restored.first} chats (${restored.second} messages) from ${remote.source}.",
            ),
        )
    }

    private data class RemoteSnapshot(
        val snapshot: JSONObject? = null,
        val source: String = "",
        val error: String? = null,
    )

    /**
     * Downloads the cloud snapshot from every connected source and returns the
     * newest one (by `exportedAtMillis`), so a stale X-Brain copy never shadows
     * a fresher direct Google Drive backup (or vice versa).
     */
    private suspend fun downloadSnapshot(prefs: UserPreferences): RemoteSnapshot {
        val candidates = mutableListOf<Pair<JSONObject, String>>()
        var lastError: String? = null

        val hubKey = readHubKey(prefs)
        if (!hubKey.isNullOrBlank()) {
            val base = normalizeHubBase(prefs.hubBaseUrl)
            val req = Request.Builder()
                .url("$base/chat-history/restore")
                .header("X-VMPJ-Key", hubKey)
                .header("Authorization", "Bearer $hubKey")
                .header("Accept", "application/json")
                .get()
                .build()
            when (val res = httpClient.execute(req)) {
                is VmResult.Success -> {
                    val parsed = runCatching { JSONObject(res.value).optJSONObject("snapshot") }.getOrNull()
                    if (parsed != null) candidates += parsed to "X-Brain"
                }
                is VmResult.Failure -> lastError = res.error.summary
            }
        }

        val driveToken = readGoogleDriveToken(prefs)
        if (!driveToken.isNullOrBlank()) {
            downloadFromGoogleDrive(driveToken).fold(
                onSuccess = { jsonText ->
                    runCatching { JSONObject(jsonText) }.getOrNull()?.let { candidates += it to "Google Drive" }
                },
                onFailure = { lastError = it.message },
            )
        }

        if (candidates.isEmpty()) return RemoteSnapshot(error = lastError)
        val (snapshot, source) = candidates.maxByOrNull { it.first.optLong("exportedAtMillis", 0L) }!!
        return RemoteSnapshot(snapshot = snapshot, source = source, error = lastError)
    }

    /**
     * Merges a cloud snapshot into Room. Conversations/messages/tools are
     * upserted by id; a conversation's metadata is replaced only when the cloud
     * copy is strictly newer (`updatedAtMillis`), tombstones delete local chats
     * that are not newer than the deletion. One bad row (e.g. a projectId whose
     * project does not exist on this device) never aborts the whole restore.
     *
     * @return (chats inserted or updated, messages inserted or updated)
     */
    internal suspend fun applySnapshot(snapshot: JSONObject): Pair<Int, Int> {
        var restoredChats = 0
        var restoredMessages = 0
        var restoredMessagesLocal = 0

        // 1) Tombstones: merge, then apply deletions to not-newer local chats.
        val tombstones = loadTombstones().toMutableMap()
        val tombArray = snapshot.optJSONArray("tombstones") ?: JSONArray()
        for (i in 0 until tombArray.length()) {
            val t = tombArray.optJSONObject(i) ?: continue
            val id = t.optString("id")
            if (id.isBlank()) continue
            val deletedAt = t.optLong("deletedAtMillis", 0L)
            val known = tombstones[id] ?: 0L
            if (deletedAt > known) tombstones[id] = deletedAt
        }
        for ((id, deletedAt) in tombstones) {
            val local = conversationDao.getById(id) ?: continue
            if (isDeletedByTombstone(deletedAt, local.updatedAtMillis)) {
                conversationDao.deleteById(id)
            }
        }
        saveTombstones(pruneTombstones(tombstones))

        // 2) Conversations.
        val convArray = snapshot.optJSONArray("conversations") ?: JSONArray()
        val liveConvIds = mutableSetOf<String>()
        for (i in 0 until convArray.length()) {
            val c = convArray.optJSONObject(i) ?: continue
            val id = c.optString("id")
            if (id.isBlank()) continue
            val chat = ConversationEntity(
                id = id,
                title = c.optString("title", "Restored Chat"),
                projectId = c.optString("projectId").takeIf { it.isNotBlank() },
                serverId = c.optString("serverId").takeIf { it.isNotBlank() },
                workingDirectory = c.optString("workingDirectory").takeIf { it.isNotBlank() },
                providerId = c.optString("providerId", "omniroute"),
                modelId = c.optString("modelId", ""),
                providerSessionId = c.optString("providerSessionId").takeIf { it.isNotBlank() },
                promptTokens = c.optLong("promptTokens", 0L),
                completionTokens = c.optLong("completionTokens", 0L),
                createdAtMillis = c.optLong("createdAtMillis", System.currentTimeMillis()),
                updatedAtMillis = c.optLong("updatedAtMillis", System.currentTimeMillis()),
                isArchived = c.optBoolean("isArchived", false),
            )
            // A deletion newer than this copy wins over the stale cloud row.
            if (isDeletedByTombstone(tombstones[id], chat.updatedAtMillis)) continue

            val existing = conversationDao.getById(id)
            val shouldApply = shouldApplyRemoteConversation(existing?.updatedAtMillis, chat.updatedAtMillis)
            if (!shouldApply) {
                liveConvIds += id
                continue
            }
            val applied = runCatching { conversationDao.upsert(chat) }
                .recoverCatching { conversationDao.upsert(chat.copy(projectId = null)) }
                .isSuccess
            if (applied) {
                liveConvIds += id
                restoredChats++
            } else {
                VmLog.w(LogCategory.AI, TAG, "Could not restore conversation $id; skipped")
            }
        }

        // 3) Messages (with reasoning / error text / token count / model).
        val msgArray = snapshot.optJSONArray("messages") ?: JSONArray()
        val messagesByConv = mutableMapOf<String, MutableList<MessageEntity>>()
        for (i in 0 until msgArray.length()) {
            val m = msgArray.optJSONObject(i) ?: continue
            val convId = m.optString("conversationId")
            if (convId.isBlank() || convId !in liveConvIds) continue
            val entity = MessageEntity(
                id = m.optString("id"),
                conversationId = convId,
                role = runCatching { MessageRole.valueOf(m.optString("role", "USER")) }.getOrDefault(MessageRole.USER),
                content = m.optString("content", ""),
                reasoning = m.optString("reasoning").takeIf { it.isNotBlank() },
                status = runCatching { MessageStatus.valueOf(m.optString("status", "COMPLETE")) }.getOrDefault(MessageStatus.COMPLETE),
                errorText = m.optString("errorText").takeIf { it.isNotBlank() },
                tokenCount = m.optInt("tokenCount", 0),
                modelId = m.optString("modelId").takeIf { it.isNotBlank() },
                sequence = m.optLong("sequence", i.toLong()),
                createdAtMillis = m.optLong("createdAtMillis", System.currentTimeMillis()),
            )
            if (entity.id.isBlank()) continue
            messagesByConv.getOrPut(convId) { mutableListOf() }.add(entity)
        }
        for ((convId, rows) in messagesByConv) {
            val inserted = runCatching {
                val localById = conversationDao.snapshotMessages(convId).associateBy { it.id }
                val newRows = rows.filter { it.id !in localById }
                if (newRows.isNotEmpty()) {
                    conversationDao.insertRestored(newRows)
                    restoredMessagesLocal += newRows.size
                }
                for (row in rows) {
                    val local = localById[row.id] ?: continue
                    if (local != row) {
                        messageDao.upsert(row)
                        restoredMessagesLocal += 1
                    }
                }
            }
            if (inserted.isFailure) {
                VmLog.w(LogCategory.AI, TAG, "Some messages for $convId could not be restored: ${inserted.exceptionOrNull()?.message}")
            }
        }
        restoredMessages += restoredMessagesLocal

        // 4) Tool executions, upserted; a run still marked RUNNING on another
        // device can never resume here, so it restores as CANCELLED.
        val toolArray = snapshot.optJSONArray("toolExecutions") ?: JSONArray()
        for (i in 0 until toolArray.length()) {
            val t = toolArray.optJSONObject(i) ?: continue
            val convId = t.optString("conversationId")
            val toolId = t.optString("id")
            if (convId.isBlank() || toolId.isBlank() || convId !in liveConvIds) continue
            val status = runCatching { ToolExecutionStatus.valueOf(t.optString("status", "FAILED")) }
                .getOrDefault(ToolExecutionStatus.FAILED)
            val entity = ToolExecutionEntity(
                id = toolId,
                conversationId = convId,
                messageId = t.optString("messageId").takeIf { it.isNotBlank() },
                taskId = t.optString("taskId").takeIf { it.isNotBlank() },
                toolName = t.optString("toolName", ""),
                providerCallId = t.optString("providerCallId").takeIf { it.isNotBlank() },
                argumentsJson = t.optString("argumentsJson", "{}"),
                status = if (status == ToolExecutionStatus.RUNNING) ToolExecutionStatus.CANCELLED else status,
                resultText = t.optString("resultText").takeIf { it.isNotBlank() },
                errorText = t.optString("errorText").takeIf { it.isNotBlank() },
                requiresApproval = t.optBoolean("requiresApproval", false),
                riskLevel = t.optString("riskLevel", "provider-managed"),
                startedAtMillis = t.optLong("startedAtMillis", 0L),
                finishedAtMillis = t.optLong("finishedAtMillis", 0L),
            )
            runCatching { toolExecutionDao.upsert(entity) }
        }

        return restoredChats to restoredMessages
    }

    internal fun serializeSnapshot(
        conversations: List<ConversationEntity>,
        messages: List<MessageEntity>,
        toolExecutions: List<ToolExecutionEntity>,
        tombstones: Map<String, Long>,
    ): JSONObject = JSONObject().apply {
        put("version", SNAPSHOT_VERSION)
        put("exportedAtMillis", System.currentTimeMillis())
        put("conversations", JSONArray().apply {
            conversations.forEach { c ->
                put(JSONObject().apply {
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
                })
            }
        })
        put("messages", JSONArray().apply {
            messages.forEach { m ->
                put(JSONObject().apply {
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
                })
            }
        })
        put("toolExecutions", JSONArray().apply {
            toolExecutions.forEach { t ->
                put(JSONObject().apply {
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
                })
            }
        })
        put("tombstones", JSONArray().apply {
            tombstones.forEach { (id, deletedAt) ->
                put(JSONObject().apply {
                    put("id", id)
                    put("deletedAtMillis", deletedAt)
                })
            }
        })
    }

    // --- tombstone store (local-only deletion memory) --------------------------

    private fun loadTombstones(): Map<String, Long> {
        val raw = tombstonePrefs.getString(TOMBSTONE_KEY, null) ?: return emptyMap()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyMap()
        val out = mutableMapOf<String, Long>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isNotBlank()) out[id] = o.optLong("deletedAtMillis", 0L)
        }
        return out
    }

    private fun saveTombstones(tombstones: Map<String, Long>) {
        val arr = JSONArray()
        tombstones.forEach { (id, deletedAt) ->
            arr.put(JSONObject().apply {
                put("id", id)
                put("deletedAtMillis", deletedAt)
            })
        }
        tombstonePrefs.edit().putString(TOMBSTONE_KEY, arr.toString()).apply()
    }

    private fun pruneTombstones(tombstones: Map<String, Long>): Map<String, Long> {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MILLIS
        return tombstones.filterValues { it >= cutoff }
    }

    // --- credentials / endpoints ------------------------------------------------

    private suspend fun readHubKey(prefs: UserPreferences): String? {
        return when (val res = hubCredentialManager.read()) {
            is VmResult.Success -> {
                val secret = res.value ?: return null
                val key = secret.useAsString { it.trim() }
                secret.wipe()
                key.takeIf { it.isNotBlank() }
            }
            is VmResult.Failure -> null
        }
    }

    private suspend fun readGoogleDriveToken(prefs: UserPreferences): String? {
        val id = prefs.googleDriveTokenCredentialId ?: return null
        return when (val res = credentialStore.read(id)) {
            is VmResult.Success -> {
                val tok = res.value.useAsString { it.trim() }
                res.value.wipe()
                tok.takeIf { it.isNotBlank() }
            }
            is VmResult.Failure -> null
        }
    }

    private fun normalizeHubBase(raw: String): String {
        val trimmed = raw.trim().ifBlank { UserPreferences.DEFAULT_HUB_BASE_URL }
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        val root = withScheme.substringBefore("/wp-admin").substringBefore("/wp-json").removeSuffix("/")
        return "$root/wp-json/xcodes/v1"
    }

    // --- Google Drive (direct, on-device token) ---------------------------------

    private fun uploadToGoogleDrive(token: String, content: String): Result<String> = runCatching {
        val query = URLEncoder.encode("name='xcodes-chat-history-v1.json' and trashed=false", "UTF-8")
        val searchReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?q=$query&fields=files(id,name)")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val existingId = rawClient.newCall(searchReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Drive search HTTP ${resp.code}")
            JSONObject(body).optJSONArray("files")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
        }

        val metadata = JSONObject().apply {
            put("name", "xcodes-chat-history-v1.json")
            put("mimeType", "application/json")
        }.toString()

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addPart(metadata.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .addPart(content.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .build()

        val uploadUrl = if (existingId != null) {
            "https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=multipart"
        } else {
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"
        }
        val uploadReq = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $token")
            .method(if (existingId != null) "PATCH" else "POST", multipart)
            .build()
        rawClient.newCall(uploadReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Drive upload HTTP ${resp.code}: $body")
            JSONObject(body).optString("id", existingId ?: "ok")
        }
    }

    private fun downloadFromGoogleDrive(token: String): Result<String> = runCatching {
        val query = URLEncoder.encode("name='xcodes-chat-history-v1.json' and trashed=false", "UTF-8")
        val searchReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?q=$query&orderBy=modifiedTime desc&fields=files(id,name)")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val fileId = rawClient.newCall(searchReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Drive search HTTP ${resp.code}")
            JSONObject(body).optJSONArray("files")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
                ?: error("No xcodes-chat-history-v1.json found in Google Drive")
        }
        val dlReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        rawClient.newCall(dlReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Drive download HTTP ${resp.code}")
            body
        }
    }

    private companion object {
        const val TAG = "ChatHistorySyncService"
        const val SNAPSHOT_VERSION = 2
        const val BACKUP_DEBOUNCE_MILLIS = 2_500L
        const val TOMBSTONE_PREFS = "chat_sync_tombstones"
        const val TOMBSTONE_KEY = "deleted_conversations"
        const val TOMBSTONE_TTL_MILLIS = 90L * 24 * 60 * 60 * 1000
    }
}
