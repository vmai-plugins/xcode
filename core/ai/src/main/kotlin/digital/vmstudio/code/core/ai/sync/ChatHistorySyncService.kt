package digital.vmstudio.code.core.ai.sync

import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.dao.ConversationDao
import digital.vmstudio.code.core.database.entity.ConversationEntity
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.MessageRole
import digital.vmstudio.code.core.database.entity.MessageStatus
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.store.HubCredentialManager
import digital.vmstudio.code.core.security.store.SecureCredentialStore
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

/**
 * Backs up and restores X-Codes Room chat history (conversations + messages) to:
 * 1. X-Brain Hub REST (`/wp-json/xcodes/v1/chat-history/backup` & `/restore`), which also mirrors to Google Drive on the server.
 * 2. Directly to Google Drive (`X-Codes Backups/xcodes-chat-history-v1.json`) when a Google Drive OAuth token is stored on-device.
 */
@Singleton
class ChatHistorySyncService @Inject constructor(
    private val conversationDao: ConversationDao,
    private val preferencesRepository: UserPreferencesRepository,
    private val hubCredentialManager: HubCredentialManager,
    private val credentialStore: SecureCredentialStore,
    private val httpClient: VmHttpClient,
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
     * Schedules a silent, debounced background cloud backup after any chat message or update.
     */
    fun scheduleAutoBackup() {
        pendingBackupJob?.cancel()
        pendingBackupJob = syncScope.launch {
            delay(2_500L)
            runCatching { backupNow() }
        }
    }

    suspend fun backupNow(): VmResult<ChatSyncSummary> = withContext(ioDispatcher) {
        val conversations = conversationDao.observeAll().first()
        val allMessages = mutableListOf<MessageEntity>()
        for (conv in conversations) {
            allMessages += conversationDao.snapshotMessages(conv.id)
        }

        val snapshotJson = serializeSnapshot(conversations, allMessages).toString()
        val prefs = preferencesRepository.preferences.first()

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

    suspend fun restoreNow(): VmResult<ChatSyncSummary> = withContext(ioDispatcher) {
        val prefs = preferencesRepository.preferences.first()
        var snapshotObj: JSONObject? = null
        var sourceLabel = ""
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
                    if (parsed != null) {
                        snapshotObj = parsed
                        sourceLabel = "X-Brain"
                    }
                }
                is VmResult.Failure -> lastError = res.error.summary
            }
        }

        if (snapshotObj == null) {
            val driveToken = readGoogleDriveToken(prefs)
            if (!driveToken.isNullOrBlank()) {
                downloadFromGoogleDrive(driveToken).fold(
                    onSuccess = { jsonText ->
                        snapshotObj = runCatching { JSONObject(jsonText) }.getOrNull()
                        if (snapshotObj != null) sourceLabel = "Google Drive"
                    },
                    onFailure = { lastError = it.message },
                )
            }
        }

        val snapshot = snapshotObj ?: return@withContext VmResult.Failure(
            VmError.Network(
                summary = "No cloud chat backup found",
                reason = lastError ?: "Back up your chats first or connect X-Brain / Google Drive.",
            ),
        )

        val restored = applySnapshot(snapshot)
        VmResult.Success(
            ChatSyncSummary(
                conversationsCount = restored.first,
                messagesCount = restored.second,
                syncedToXBrain = sourceLabel == "X-Brain",
                syncedToGoogleDrive = sourceLabel == "Google Drive",
                detail = "Restored ${restored.first} chats (${restored.second} messages) from $sourceLabel.",
            ),
        )
    }

    private suspend fun applySnapshot(snapshot: JSONObject): Pair<Int, Int> {
        val convArray = snapshot.optJSONArray("conversations") ?: JSONArray()
        val msgArray = snapshot.optJSONArray("messages") ?: JSONArray()
        val messagesByConv = mutableMapOf<String, MutableList<MessageEntity>>()
        for (i in 0 until msgArray.length()) {
            val m = msgArray.optJSONObject(i) ?: continue
            val convId = m.optString("conversationId")
            if (convId.isBlank()) continue
            val entity = MessageEntity(
                id = m.optString("id"),
                conversationId = convId,
                role = runCatching { MessageRole.valueOf(m.optString("role", "USER")) }.getOrDefault(MessageRole.USER),
                content = m.optString("content", ""),
                status = runCatching { MessageStatus.valueOf(m.optString("status", "COMPLETE")) }.getOrDefault(MessageStatus.COMPLETE),
                sequence = m.optLong("sequence", i.toLong()),
                createdAtMillis = m.optLong("createdAtMillis", System.currentTimeMillis()),
            )
            messagesByConv.getOrPut(convId) { mutableListOf() }.add(entity)
        }

        var restoredChats = 0
        var restoredMessages = 0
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
            val rows = messagesByConv[id].orEmpty()
            val existing = conversationDao.getById(id)
            if (existing == null) {
                conversationDao.upsert(chat)
                if (rows.isNotEmpty()) {
                    conversationDao.insertRestored(rows)
                }
                restoredChats++
                restoredMessages += rows.size
            } else {
                val existingMsgIds = conversationDao.snapshotMessages(id).map { it.id }.toSet()
                val newRows = rows.filter { it.id !in existingMsgIds }
                if (newRows.isNotEmpty()) {
                    conversationDao.insertRestored(newRows)
                    restoredMessages += newRows.size
                }
            }
        }
        return restoredChats to restoredMessages
    }

    private fun serializeSnapshot(
        conversations: List<ConversationEntity>,
        messages: List<MessageEntity>,
    ): JSONObject = JSONObject().apply {
        put("version", 1)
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
                    put("status", m.status.name)
                    put("sequence", m.sequence)
                    put("createdAtMillis", m.createdAtMillis)
                })
            }
        })
    }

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
}
