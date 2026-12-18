package digital.vmstudio.code.core.connectors.backup

import android.content.Context
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.common.result.VmErrorException
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.vmCatching
import digital.vmstudio.code.core.connectors.google.GoogleWorkspaceTokenProvider
import digital.vmstudio.code.core.database.VmDatabase
import digital.vmstudio.code.core.database.entity.MessageStatus
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlin.coroutines.coroutineContext

data class ChatBackupState(
    val account: String? = null,
    val enabled: Boolean = false,
    val busy: Boolean = false,
    val lastBackup: Long = 0,
    val message: String? = null,
    val folderId: String? = null,
)

@Singleton
class ChatBackupService @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val preferences: UserPreferencesRepository,
    private val tokens: GoogleWorkspaceTokenProvider,
    private val drive: ChatBackupDrive,
    private val database: VmDatabase,
    private val coordinator: AgentExecutionCoordinator,
) {
    private val prefs = context.getSharedPreferences("drive_chat_backup_v1", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val _state = MutableStateFlow(ChatBackupState())
    val state: kotlinx.coroutines.flow.StateFlow<ChatBackupState> = _state
    private var observer: Job? = null
    private val deviceId by lazy {
        prefs.getString("device-id", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("device-id", it).apply()
        }
    }

    @Synchronized
    fun start(scope: CoroutineScope) {
        if (observer != null) return
        ChatBackupWorker.periodic(context)
        observer = scope.launch {
            combine(preferences.preferences, database.invalidationTracker.createFlow("conversation", "message"),
                coordinator.runningConversations) { account, _, _ ->
                account.googleWorkspaceEmail?.takeIf {
                    account.googleDriveTokenCredentialId != null || account.googleDriveRefreshTokenCredentialId != null
                }
            }.collectLatest { email ->
                if (_state.value.account != email) {
                    _state.value = ChatBackupState(
                        account = email,
                        enabled = email != null && prefs.getBoolean(key(email, "enabled"), false),
                        lastBackup = email?.let { prefs.getLong(key(it, "last"), 0) } ?: 0,
                        folderId = email?.let { prefs.getString(key(it, "folder"), null) },
                    )
                }
                if (_state.value.enabled && email != null) {
                    delay(5_000)
                    ChatBackupWorker.enqueue(context)
                }
            }
        }
    }

    fun enable(account: String, enabled: Boolean) {
        if (state.value.account != account) return
        prefs.edit().putBoolean(key(account, "enabled"), enabled).apply()
        _state.value = state.value.copy(enabled = enabled, message = if (enabled) "Backup queued" else "Automatic backup paused")
        if (enabled) ChatBackupWorker.enqueue(context, immediately = true)
    }

    private suspend fun checkAccount(account: String) {
        coroutineContext.ensureActive()
        val current = preferences.preferences.first()
        check(current.googleWorkspaceEmail == account &&
            (current.googleDriveTokenCredentialId != null || current.googleDriveRefreshTokenCredentialId != null)) {
            "Google account changed. Reopen chat backup."
        }
    }

    suspend fun backup(): VmResult<Unit> = withContext(Dispatchers.IO) { backupSnapshots() }

    private suspend fun backupSnapshots(): VmResult<Unit> = mutex.withLock {
        val currentPreferences = preferences.preferences.first()
        val account = currentPreferences.googleWorkspaceEmail?.takeIf {
            currentPreferences.googleDriveTokenCredentialId != null || currentPreferences.googleDriveRefreshTokenCredentialId != null
        }
        if (account == null || !prefs.getBoolean(key(account, "enabled"), false)) return@withLock VmResult.Success(Unit)
        if (state.value.account != account) {
            _state.value = ChatBackupState(account, enabled = true,
                lastBackup = prefs.getLong(key(account, "last"), 0),
                folderId = prefs.getString(key(account, "folder"), null))
        }
        _state.value = state.value.copy(busy = true, message = "Backing up chats…")
        val response = perform(account) { token ->
                checkAccount(account)
                val folder = drive.folder(token)
                val stored = drive.list(token, folder.id).associateBy { it.name }
                val chats = database.conversationDao().backupConversations()
                require(chats.size <= 1000) { "Backups currently support up to 1,000 chats." }
                var pending = false
                for (chat in chats) {
                    checkAccount(account)
                    if (!prefs.getBoolean(key(account, "enabled"), false)) break
                    if (coordinator.isRunning(chat.id)) { pending = true; continue }
                    val saved = database.withTransaction {
                        val current = database.conversationDao().getById(chat.id) ?: return@withTransaction null
                        require(database.messageDao().backupContentBytes(chat.id) <= 3 * 1024 * 1024) {
                            "A chat exceeds the backup size limit. Export it before deleting this app."
                        }
                        val messages = database.messageDao().backupMessages(chat.id)
                        require(messages.size <= 20_000) { "A chat has too many messages for backup." }
                        if (messages.any { it.status in setOf(MessageStatus.PENDING, MessageStatus.STREAMING) }) {
                            pending = true
                            null
                        }
                        else snapshot(current, messages, deviceId)
                    } ?: continue
                    val body = snapshotJson.encodeToString(saved)
                    require(body.toByteArray().size <= ChatBackupDrive.MAX_SNAPSHOT_BYTES) {
                        "A chat exceeds 4 MB. Export it separately before deleting this app."
                    }
                    val name = fileName(saved, body)
                    if (name in stored || prefs.getString(key(account, "restored-" + chat.id), null) == snapshotHash(body)) continue
                    val file = drive.upload(token, folder.id, name, body)
                    val uploaded = drive.read(token, file)
                    check(snapshotHash(uploaded) == snapshotHash(body)) { "Drive read-back did not match the chat." }
                }
                checkAccount(account)
                if (prefs.getBoolean(key(account, "enabled"), false)) {
                    val now = System.currentTimeMillis()
                    prefs.edit().putLong(key(account, "last"), now).putString(key(account, "folder"), folder.id).apply()
                    _state.value = state.value.copy(lastBackup = now, folderId = folder.id,
                        message = if (pending) "Saved available chats. Active chats will back up when they finish." else "Backup verified")
                }
        }
        finish(account, response)
        response
    }

    /** Restores a stable copy. Existing chats are never overwritten by a cloud snapshot. */
    suspend fun restore(): VmResult<Unit> = withContext(Dispatchers.IO) { restoreSnapshots() }

    private suspend fun restoreSnapshots(): VmResult<Unit> = mutex.withLock {
        val account = state.value.account ?: return@withLock VmResult.Failure(
            digital.vmstudio.code.core.common.error.VmError.Authentication("Connect Google Workspace to restore chats."),
        )
        _state.value = state.value.copy(busy = true, message = "Restoring chat snapshots…")
        val response = perform(account) { token ->
                checkAccount(account)
                val folders = drive.list(token, null, folders = true)
                val files = folders.flatMap { drive.list(token, it.id) }.distinctBy { it.id }
                val latest = files.mapNotNull { file ->
                    parseSnapshotName(file.name)?.let { it to file }
                }.groupBy { it.first.first }.values.flatMap { versions ->
                    val timestamp = versions.maxOf { it.first.second }
                    versions.filter { it.first.second == timestamp }.map { it.second }.distinctBy { it.name }
                }
                var restored = 0
                for (file in latest) {
                    checkAccount(account)
                    val body = drive.read(token, file)
                    val saved = snapshotJson.decodeFromString<ChatSnapshot>(body).also { it.validate() }
                    check(fileName(saved, body) == file.name) { "A backup file failed its integrity check." }
                    val id = restoredId(saved)
                    database.withTransaction {
                        checkAccount(account)
                        val local = database.conversationDao().getById(saved.id)
                        if (local != null) {
                            val messages = database.messageDao().backupMessages(saved.id)
                            if (snapshot(local, messages, saved.deviceId) == saved) return@withTransaction
                        }
                        if (database.conversationDao().getById(id) != null) return@withTransaction
                        val server = saved.serverId?.takeIf { database.serverDao().getById(it) != null }
                        database.conversationDao().upsert(saved.entity(id, saved.title + " (Drive restore)", server))
                        saved.messages.forEach { message ->
                            database.messageDao().upsert(message.entity(id, restoredMessageId(id, message.id)))
                        }
                        restored++
                    }
                    val restoredChat = database.conversationDao().getById(id)
                    if (restoredChat != null) {
                        val messages = database.messageDao().backupMessages(id)
                        prefs.edit().putString(key(account, "restored-" + id),
                            snapshotHash(snapshotJson.encodeToString(snapshot(restoredChat, messages, deviceId)))).apply()
                    }
                }
                checkAccount(account)
                _state.value = state.value.copy(message = "$restored chats restored. Reconnect project servers before running tools.")
        }
        finish(account, response)
        response
    }

    private fun finish(account: String, result: VmResult<Unit>) {
        if (state.value.account != account) return
        _state.value = state.value.copy(busy = false,
            message = (result as? VmResult.Failure)?.error?.summary ?: state.value.message)
    }

    private suspend fun perform(account: String, action: suspend (String) -> Unit): VmResult<Unit> {
        try {
            return tokens.withDriveAccess { token ->
                vmCatching(
                    mapper = { error ->
                        when (error) {
                            is VmErrorException -> error.error
                            else -> VmError.Storage(error.message ?: "Drive backup could not complete.")
                        }
                    },
                ) {
                    checkAccount(account)
                    action(token)
                }
            }
        } finally {
            if (state.value.account == account) _state.value = state.value.copy(busy = false)
        }
    }

    private fun key(email: String, field: String) = snapshotHash(email.lowercase()) + "-" + field
}
