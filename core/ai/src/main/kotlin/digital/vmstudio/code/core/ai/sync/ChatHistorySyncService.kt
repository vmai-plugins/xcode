package digital.vmstudio.code.core.ai.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.net.NetworkMonitor
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.dao.ConversationDao
import digital.vmstudio.code.core.database.dao.ToolExecutionDao
import digital.vmstudio.code.core.database.entity.MessageEntity
import digital.vmstudio.code.core.database.entity.ToolExecutionEntity
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.google.GoogleWorkspaceTokenManager
import digital.vmstudio.code.core.security.store.HubCredentialManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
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

enum class ChatSyncState {
    IDLE,
    SYNCING,
    SUCCESS,
    PARTIAL,
    AUTH_REQUIRED,
    ACCOUNT_CHANGED,
    NOT_CONFIGURED,
    ERROR,
}

/** Durable, user-visible state of the chat history sync subsystem. */
data class ChatSyncStatus(
    val state: ChatSyncState = ChatSyncState.IDLE,
    val detail: String = "",
    val accountEmail: String? = null,
    val lastSyncedAtMillis: Long = 0L,
    val lastAttemptAtMillis: Long = 0L,
    val conversationsCount: Int = 0,
    val messagesCount: Int = 0,
    val malformedCount: Int = 0,
    val pendingProjectLinks: Int = 0,
    val pendingChanges: Boolean = false,
    val syncedToXBrain: Boolean = false,
    val syncedToGoogleDrive: Boolean = false,
)

/** A remote conversation replaces the local copy only when it is strictly newer. */
internal fun shouldApplyRemoteConversation(localUpdatedAtMillis: Long?, remoteUpdatedAtMillis: Long): Boolean =
    localUpdatedAtMillis == null || remoteUpdatedAtMillis > localUpdatedAtMillis

/** A tombstone deletes a conversation unless the conversation changed after the deletion. */
internal fun isDeletedByTombstone(tombstoneDeletedAtMillis: Long?, conversationUpdatedAtMillis: Long): Boolean =
    tombstoneDeletedAtMillis != null && tombstoneDeletedAtMillis >= conversationUpdatedAtMillis

/**
 * A remote conversation is merged when it is missing locally, strictly newer, or
 * at the same timestamp (additive repair of missing messages without overwriting
 * local rows).
 */
internal fun shouldMergeRemoteConversation(localUpdatedAtMillis: Long?, remoteUpdatedAtMillis: Long): Boolean =
    localUpdatedAtMillis == null || remoteUpdatedAtMillis >= localUpdatedAtMillis

/**
 * Backs up and restores the full X-Codes chat history (conversations, messages
 * with reasoning/errors, tool executions, and deletion tombstones) to X-Brain Hub
 * and account-scoped Google Drive files.
 *
 * All Google calls resolve through [GoogleWorkspaceTokenManager], so expired
 * access tokens are refreshed transparently and refresh-token-only installs work.
 * Sync is account-isolated: Drive files and tombstones are partitioned by the
 * normalized Google account email and snapshots tagged with a different account
 * are rejected instead of merged.
 */
@Suppress("TooManyFunctions")
@Singleton
class ChatHistorySyncService @Inject constructor(
    private val conversationDao: ConversationDao,
    private val toolExecutionDao: ToolExecutionDao,
    private val preferencesRepository: UserPreferencesRepository,
    private val hubCredentialManager: HubCredentialManager,
    private val tokenManager: GoogleWorkspaceTokenManager,
    private val httpClient: VmHttpClient,
    private val networkMonitor: NetworkMonitor,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val syncScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val syncMutex = Mutex()
    private val statusLock = Any()
    private var pendingBackupJob: Job? = null
    @Volatile private var hasAutoRestoredThisSession = false

    private val tombstonePrefs by lazy { context.getSharedPreferences(TOMBSTONE_PREFS, Context.MODE_PRIVATE) }
    private val syncStatePrefs by lazy { context.getSharedPreferences(SYNC_STATE_PREFS, Context.MODE_PRIVATE) }
    private val pendingProjectPrefs by lazy { context.getSharedPreferences(PENDING_PROJECT_PREFS, Context.MODE_PRIVATE) }

    @Volatile private var cachedAccountEmail: String? = normalizeAccountEmail(
        runCatching { syncStatePrefs.getString(KEY_ACCOUNT_EMAIL, null) }.getOrNull(),
    )

    private val _status = MutableStateFlow(loadPersistedStatus())
    val status: StateFlow<ChatSyncStatus> = _status.asStateFlow()

    /**
     * Starts automatic cloud sync: schedules periodic WorkManager syncing, watches
     * credential/account changes and reconnects, and restores once per session.
     */
    fun startAutoSyncObserver() {
        syncScope.launch {
            schedulePeriodicSync()
            launch { observeCredentials() }
            launch { observeNetwork() }
        }
    }

    private suspend fun observeCredentials() {
        preferencesRepository.preferences
            .map { prefs ->
                SyncConfig(
                    hubId = prefs.hubApiKeyCredentialId,
                    driveId = prefs.googleDriveTokenCredentialId,
                    refreshId = prefs.googleDriveRefreshTokenCredentialId,
                    accountEmail = normalizeAccountEmail(prefs.googleWorkspaceAccountEmail),
                    hubBaseUrl = prefs.hubBaseUrl,
                )
            }
            .distinctUntilChanged()
            .collect { cfg ->
                if (cfg.accountEmail != null) rememberAccount(cfg.accountEmail)
                updateStatus { current ->
                    current.copy(accountEmail = cfg.accountEmail ?: current.accountEmail)
                }
                if (!cfg.configured()) {
                    updateStatus {
                        it.copy(
                            state = ChatSyncState.NOT_CONFIGURED,
                            detail = "Connect Google Workspace or X-Brain Hub to sync chat history.",
                        )
                    }
                    return@collect
                }
                if (networkMonitor.isOnlineNow() == false) return@collect
                if (!hasAutoRestoredThisSession) {
                    val restored = restoreNow()
                    if (restored is VmResult.Success) hasAutoRestoredThisSession = true
                }
                if (_status.value.pendingChanges || _status.value.lastSyncedAtMillis == 0L) {
                    runCatching { syncLocked(manual = false, allowAccountSwitch = false) }
                }
            }
    }

    private suspend fun observeNetwork() {
        networkMonitor.isOnline.distinctUntilChanged().collect { online ->
            if (!online) return@collect
            val prefs = preferencesRepository.preferences.first()
            if (!isConfigured(prefs)) return@collect
            val now = System.currentTimeMillis()
            val lastAttempt = _status.value.lastAttemptAtMillis
            if (now - lastAttempt < RECONNECT_SYNC_MIN_INTERVAL_MILLIS &&
                !_status.value.pendingChanges
            ) {
                return@collect
            }
            runCatching { syncLocked(manual = false, allowAccountSwitch = false) }
        }
    }

    /** Called when the app comes to the foreground; syncs if stale or dirty. */
    fun onAppForeground() {
        syncScope.launch {
            runCatching {
                val prefs = preferencesRepository.preferences.first()
                if (!isConfigured(prefs) || networkMonitor.isOnlineNow() == false) return@launch
                val now = System.currentTimeMillis()
                val status = _status.value
                if (!status.pendingChanges &&
                    now - status.lastAttemptAtMillis < FOREGROUND_SYNC_STALE_MILLIS
                ) {
                    return@launch
                }
                syncLocked(manual = false, allowAccountSwitch = false)
            }.onFailure { VmLog.w(LogCategory.AI, TAG, "Foreground chat sync failed: ${it.message}") }
        }
    }

    /**
     * Schedules a silent, debounced background cloud backup after any chat change.
     */
    fun scheduleAutoBackup() {
        updateStatus { it.copy(pendingChanges = true) }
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
        val buckets = loadTombstoneBuckets()
        val bucket = buckets.getOrPut(tombstoneBucketKey(cachedAccountEmail)) { mutableMapOf() }
        bucket[conversationId] = System.currentTimeMillis()
        buckets[tombstoneBucketKey(cachedAccountEmail)] = pruneTombstones(bucket).toMutableMap()
        saveTombstoneBuckets(buckets)
        updateStatus { it.copy(pendingChanges = true) }
    }

    /** Never throws: a sync failure is reported as [VmResult.Failure], never a crash. */
    suspend fun backupNow(): VmResult<ChatSyncSummary> = runSyncSafely {
        syncMutex.withLock { syncLocked(manual = false, allowAccountSwitch = false) }
    }

    /** Manual, user-triggered two-way sync. Confirms an account switch explicitly. */
    suspend fun syncNow(): VmResult<ChatSyncSummary> = runSyncSafely {
        syncMutex.withLock { syncLocked(manual = true, allowAccountSwitch = true) }
    }

    /** Never throws: a sync failure is reported as [VmResult.Failure], never a crash. */
    suspend fun restoreNow(): VmResult<ChatSyncSummary> = runSyncSafely {
        syncMutex.withLock { restoreLocked() }
    }

    /** Entry point for the periodic WorkManager worker. */
    suspend fun runPeriodicSync(): Boolean {
        val result = runSyncSafely {
            syncMutex.withLock { syncLocked(manual = false, allowAccountSwitch = false) }
        }
        return result is VmResult.Success
    }

    private suspend fun runSyncSafely(
        block: suspend () -> VmResult<ChatSyncSummary>,
    ): VmResult<ChatSyncSummary> = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        VmLog.w(LogCategory.AI, TAG, "Chat sync failed unexpectedly: ${t.message}")
        updateStatus {
            it.copy(
                state = ChatSyncState.ERROR,
                detail = "Chat sync failed: ${t.message ?: t.javaClass.simpleName}",
                lastAttemptAtMillis = System.currentTimeMillis(),
            )
        }
        VmResult.Failure(VmError.Network(summary = "Chat history sync failed", reason = t.message))
    }

    // --- sync pipeline ---------------------------------------------------------

    private suspend fun restoreLocked(): VmResult<ChatSyncSummary> = withContext(ioDispatcher) {
        val prefs = preferencesRepository.preferences.first()
        val hubKey = readHubKey()
        val drive = resolveDriveToken()
        val accountEmail = resolveAccountEmail(prefs, drive.token)
        markAttempt(accountEmail)
        if (hubKey.isNullOrBlank() && drive.token.isNullOrBlank()) {
            return@withContext notConfiguredFailure(drive.error)
        }
        val remote = downloadSnapshot(prefs, accountEmail, hubKey, drive.token)
        val snapshot = remote.snapshot ?: return@withContext noSnapshotFailure(remote, drive.error)
        val outcome = applyParsedSnapshot(snapshot, accountEmail)
        if (remote.legacyFileId != null) savePendingLegacyClaim(remote.legacyFileId)
        val malformed = outcome.malformed
        val detail = buildRestoreDetail(remote.source, outcome)
        val state = when {
            malformed > 0 -> ChatSyncState.PARTIAL
            else -> ChatSyncState.SUCCESS
        }
        updateStatus {
            it.copy(
                state = state,
                detail = detail,
                accountEmail = accountEmail ?: it.accountEmail,
                conversationsCount = outcome.chats,
                messagesCount = outcome.messages,
                malformedCount = malformed,
                pendingProjectLinks = outcome.pendingProjects,
                syncedToXBrain = remote.source == "X-Brain",
                syncedToGoogleDrive = remote.source != "X-Brain",
            )
        }
        VmResult.Success(
            ChatSyncSummary(
                conversationsCount = outcome.chats,
                messagesCount = outcome.messages,
                syncedToXBrain = remote.source == "X-Brain",
                syncedToGoogleDrive = remote.source != "X-Brain",
                detail = detail,
            ),
        )
    }

    @Suppress("LongMethod")
    private suspend fun syncLocked(
        manual: Boolean,
        allowAccountSwitch: Boolean,
    ): VmResult<ChatSyncSummary> = withContext(ioDispatcher) {
        val prefs = preferencesRepository.preferences.first()
        val hubKey = readHubKey()
        val drive = resolveDriveToken()
        val accountEmail = resolveAccountEmail(prefs, drive.token)
        val now = System.currentTimeMillis()
        if (hubKey.isNullOrBlank() && drive.token.isNullOrBlank()) {
            return@withContext notConfiguredFailure(drive.error)
        }
        val previousAccount = lastSyncedAccountEmail()
        if (!allowAccountSwitch && previousAccount != null && accountEmail != null &&
            previousAccount != accountEmail
        ) {
            val message = "Signed in as $accountEmail, previously synced as $previousAccount. " +
                "Local chats from $previousAccount were not uploaded automatically. " +
                "Tap Sync Now to confirm syncing this device's chats to $accountEmail."
            updateStatus {
                it.copy(
                    state = ChatSyncState.ACCOUNT_CHANGED,
                    detail = message,
                    accountEmail = accountEmail,
                    lastAttemptAtMillis = now,
                )
            }
            return@withContext VmResult.Failure(
                VmError.PermissionDenied(
                    summary = "Google account changed",
                    reason = "Chat sync is paused to isolate accounts.",
                    suggestedAction = "Open Connectors > Google Workspace and tap Sync Now to confirm.",
                    subject = accountEmail,
                ),
            )
        }
        markAttempt(accountEmail)
        val remote = downloadSnapshot(prefs, accountEmail, hubKey, drive.token)
        val snapshot = remote.snapshot
        val outcome = snapshot?.let { applyParsedSnapshot(it, accountEmail) }
        if (remote.legacyFileId != null) savePendingLegacyClaim(remote.legacyFileId)
        val pendingProjects = reattachPendingProjects()
        val malformed = outcome?.malformed ?: 0

        val conversations = conversationDao.snapshotAllConversations()
        val tombstones = pruneTombstones(loadTombstonesForAccount(accountEmail))
        if (conversations.isEmpty() && tombstones.isEmpty()) {
            val emptyMessage = if (snapshot != null && outcome != null) {
                buildRestoreDetail(remote.source, outcome)
            } else {
                "No chats to back up yet; cloud snapshot left untouched."
            }
            val state = when {
                malformed > 0 -> ChatSyncState.PARTIAL
                snapshot != null -> ChatSyncState.SUCCESS
                remote.error != null -> ChatSyncState.ERROR
                else -> ChatSyncState.SUCCESS
            }
            updateStatus {
                it.copy(
                    state = state,
                    detail = emptyMessage,
                    accountEmail = accountEmail ?: it.accountEmail,
                    lastAttemptAtMillis = now,
                    malformedCount = malformed,
                    pendingProjectLinks = pendingProjects,
                    syncedToXBrain = remote.source == "X-Brain",
                    syncedToGoogleDrive = remote.source != "X-Brain",
                )
            }
            return@withContext VmResult.Success(
                ChatSyncSummary(
                    conversationsCount = 0,
                    messagesCount = 0,
                    syncedToXBrain = remote.source == "X-Brain",
                    syncedToGoogleDrive = remote.source != "X-Brain",
                    detail = emptyMessage,
                ),
            )
        }

        // A malformed chat in the cloud snapshot must not be deleted by uploading
        // the subset we could parse; keep the cloud copy untouched for repair.
        if (malformed > 0) {
            val detail = buildRestoreDetail(remote.source, outcome!!) +
                " Cloud backup was not overwritten so the malformed chat can be repaired."
            updateStatus {
                it.copy(
                    state = ChatSyncState.PARTIAL,
                    detail = detail,
                    accountEmail = accountEmail ?: it.accountEmail,
                    lastAttemptAtMillis = now,
                    conversationsCount = conversations.size,
                    malformedCount = malformed,
                    pendingProjectLinks = pendingProjects,
                )
            }
            return@withContext VmResult.Success(
                ChatSyncSummary(
                    conversationsCount = conversations.size,
                    messagesCount = 0,
                    syncedToXBrain = false,
                    syncedToGoogleDrive = false,
                    detail = detail,
                ),
            )
        }

        val allMessages = mutableListOf<MessageEntity>()
        for (conv in conversations) allMessages += conversationDao.snapshotMessages(conv.id)
        val conversationIds = conversations.mapTo(mutableSetOf()) { it.id }
        val allTools = toolExecutionDao.snapshotAll().filter { it.conversationId in conversationIds }
        val snapshotText = buildChatSnapshotJson(
            conversations = conversations,
            messages = allMessages,
            toolExecutions = allTools,
            tombstones = tombstones,
            accountEmail = accountEmail,
        ).toString()

        val hubOutcome = uploadToHub(hubKey, snapshotText, remote.hubAccountMismatch)
        val driveOutcome = uploadToDrive(drive.token, accountEmail, snapshotText, drive.error)
        val xBrainOk = hubOutcome.ok
        val driveOk = driveOutcome.ok
        val errors = listOfNotNull(hubOutcome.error, driveOutcome.error)
        val driveAuthError = drive.error as? VmError.Authentication
            ?: (driveOutcome.errorObject as? VmError.Authentication)

        if (!xBrainOk && !driveOk) {
            val reason = errors.joinToString("; ")
                .ifBlank { "Connect X-Brain Hub or Google Workspace in Settings > Connectors first." }
            val auth = driveAuthError
            updateStatus {
                it.copy(
                    state = if (auth != null) ChatSyncState.AUTH_REQUIRED else ChatSyncState.ERROR,
                    detail = auth?.let { e -> "${e.summary}. ${e.suggestedAction.orEmpty()}".trim() }
                        ?: "Chat backup failed: $reason",
                    accountEmail = accountEmail ?: it.accountEmail,
                    lastAttemptAtMillis = now,
                    conversationsCount = conversations.size,
                    messagesCount = allMessages.size,
                    malformedCount = 0,
                    pendingProjectLinks = pendingProjects,
                )
            }
            return@withContext VmResult.Failure(
                if (driveAuthError != null && xBrainOk.not() && driveOk.not()) {
                    driveAuthError
                } else {
                    VmError.Network(summary = "Chat history backup failed", reason = reason)
                },
            )
        }

        val state = when {
            !xBrainOk || !driveOk -> ChatSyncState.PARTIAL
            else -> ChatSyncState.SUCCESS
        }
        val targets = buildList {
            if (xBrainOk) add("X-Brain")
            if (driveOk) add("Google Drive")
        }.joinToString(" & ")
        val suffix = if (errors.isNotEmpty()) " Issues: ${errors.joinToString("; ")}" else ""
        val detail = "Synced ${conversations.size} chats (${allMessages.size} messages) to $targets.$suffix"
        if (accountEmail != null) saveLastSyncedAccountEmail(accountEmail)
        updateStatus {
            it.copy(
                state = state,
                detail = detail,
                accountEmail = accountEmail ?: it.accountEmail,
                lastSyncedAtMillis = if (state == ChatSyncState.SUCCESS) now else it.lastSyncedAtMillis,
                lastAttemptAtMillis = now,
                conversationsCount = conversations.size,
                messagesCount = allMessages.size,
                malformedCount = 0,
                pendingProjectLinks = pendingProjects,
                pendingChanges = state != ChatSyncState.SUCCESS,
                syncedToXBrain = xBrainOk,
                syncedToGoogleDrive = driveOk,
            )
        }
        if (state == ChatSyncState.SUCCESS) claimPendingLegacyDriveFile(drive.token)
        VmResult.Success(
            ChatSyncSummary(
                conversationsCount = conversations.size,
                messagesCount = allMessages.size,
                syncedToXBrain = xBrainOk,
                syncedToGoogleDrive = driveOk,
                detail = detail,
            ),
        )
    }

    private suspend fun notConfiguredFailure(driveError: VmError?): VmResult.Failure {
        val detail = driveError?.let { e ->
            "${e.summary}. ${e.suggestedAction.orEmpty()}".trim()
        } ?: "Connect Google Workspace or X-Brain Hub to sync chat history."
        updateStatus {
            it.copy(
                state = if (driveError is VmError.Authentication) {
                    ChatSyncState.AUTH_REQUIRED
                } else {
                    ChatSyncState.NOT_CONFIGURED
                },
                detail = detail,
                lastAttemptAtMillis = System.currentTimeMillis(),
            )
        }
        return VmResult.Failure(
            VmError.Network(summary = "Chat sync is not connected", reason = detail),
        )
    }

    private fun noSnapshotFailure(remote: RemoteSnapshot, driveError: VmError?): VmResult.Failure {
        val auth = driveError as? VmError.Authentication
        val detail = auth?.let { "${it.summary}. ${it.suggestedAction.orEmpty()}".trim() }
            ?: ("No cloud chat backup found. " +
                (remote.error ?: "Back up your chats first or connect X-Brain / Google Workspace."))
        updateStatus {
            it.copy(
                state = when {
                    auth != null -> ChatSyncState.AUTH_REQUIRED
                    remote.rejectedReasons.isNotEmpty() -> ChatSyncState.ERROR
                    else -> ChatSyncState.ERROR
                },
                detail = detail,
                lastAttemptAtMillis = System.currentTimeMillis(),
                malformedCount = remote.malformed.size,
            )
        }
        return VmResult.Failure(
            auth ?: VmError.Network(summary = "No cloud chat backup found", reason = detail),
        )
    }

    private fun markAttempt(accountEmail: String?) {
        updateStatus {
            it.copy(
                state = ChatSyncState.SYNCING,
                detail = "Syncing chat history…",
                accountEmail = accountEmail ?: it.accountEmail,
                lastAttemptAtMillis = System.currentTimeMillis(),
            )
        }
    }

    private fun buildRestoreDetail(source: String, outcome: ApplyOutcome): String {
        val extras = buildList {
            if (outcome.malformed > 0) add("${outcome.malformed} malformed chat(s) left pending")
            if (outcome.pendingProjects > 0) add("${outcome.pendingProjects} chat(s) awaiting project link")
        }
        val suffix = if (extras.isEmpty()) "" else " (${extras.joinToString(", ")})"
        return "Restored ${outcome.chats} chats (${outcome.messages} messages) from $source$suffix."
    }

    // --- snapshot download -----------------------------------------------------

    private data class ApplyOutcome(
        val chats: Int,
        val messages: Int,
        val malformed: Int,
        val pendingProjects: Int,
    )

    private data class RemoteSnapshot(
        val snapshot: ParsedChatSnapshot? = null,
        val source: String = "",
        val error: String? = null,
        val malformed: List<String> = emptyList(),
        val rejectedReasons: List<String> = emptyList(),
        val legacyFileId: String? = null,
        val hubAccountMismatch: Boolean = false,
    )

    private data class Candidate(
        val parsed: ParsedChatSnapshot,
        val source: String,
        val legacyFileId: String? = null,
    )

    private data class DriveToken(
        val token: String? = null,
        val error: VmError? = null,
    )

    private data class ParsedOrReason(
        val parsed: ParsedChatSnapshot? = null,
        val reason: String? = null,
        val accountMismatch: Boolean = false,
    )

    private suspend fun resolveDriveToken(): DriveToken =
        when (val result = tokenManager.resolveDriveAccessToken()) {
            is VmResult.Success -> DriveToken(token = result.value)
            is VmResult.Failure -> DriveToken(error = result.error)
        }

    @Suppress("LongMethod")
    private suspend fun downloadSnapshot(
        prefs: UserPreferences,
        accountEmail: String?,
        hubKey: String?,
        driveToken: String?,
    ): RemoteSnapshot {
        val candidates = mutableListOf<Candidate>()
        val rejected = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var hubMismatch = false
        var legacyFileId: String? = null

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
                    val payload = runCatching {
                        JSONObject(res.value).optJSONObject("snapshot")?.toString()
                    }.getOrNull()
                    if (payload != null) {
                        val parsed = parseCandidate(payload, accountEmail)
                        when {
                            parsed.parsed != null -> candidates += Candidate(parsed.parsed, "X-Brain")
                            parsed.accountMismatch -> {
                                hubMismatch = true
                                rejected += "X-Brain backup belongs to another Google account and was ignored."
                            }
                            else -> rejected += "X-Brain backup rejected: ${parsed.reason}"
                        }
                    }
                }
                is VmResult.Failure -> errors += "X-Brain: ${res.error.brief()}"
            }
        }

        if (!driveToken.isNullOrBlank()) {
            val driveResult = downloadFromDriveCandidates(driveToken, accountEmail)
            legacyFileId = driveResult.legacyFileId
            when {
                driveResult.candidate != null -> candidates += driveResult.candidate
                driveResult.reason != null -> rejected += driveResult.reason
                driveResult.error != null -> errors += "Google Drive: ${driveResult.error}"
            }
        }

        val best = candidates.maxByOrNull { it.parsed.exportedAtMillis }
        return if (best != null) {
            RemoteSnapshot(
                snapshot = best.parsed,
                source = best.source,
                error = errors.joinToString("; ").ifBlank { null },
                malformed = best.parsed.malformedConversations,
                rejectedReasons = rejected,
                legacyFileId = legacyFileId,
                hubAccountMismatch = hubMismatch,
            )
        } else {
            RemoteSnapshot(
                error = (errors + rejected).joinToString("; ").ifBlank { null },
                rejectedReasons = rejected,
                hubAccountMismatch = hubMismatch,
            )
        }
    }

    private fun parseCandidate(text: String, accountEmail: String?): ParsedOrReason {
        val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: return ParsedOrReason(reason = "invalid JSON snapshot.")
        val parsed = parseChatSnapshot(root)
        if (parsed.isRejected) {
            return ParsedOrReason(reason = parsed.rejectedReason ?: "snapshot rejected.")
        }
        val snapshotAccount = parsed.accountEmail
        if (snapshotAccount != null && accountEmail != null && snapshotAccount != accountEmail) {
            return ParsedOrReason(
                reason = "snapshot belongs to $snapshotAccount, not $accountEmail.",
                accountMismatch = true,
            )
        }
        return ParsedOrReason(parsed = parsed)
    }

    private data class DriveDownloadResult(
        val candidate: Candidate? = null,
        val legacyFileId: String? = null,
        val error: String? = null,
        val reason: String? = null,
    )

    private suspend fun downloadFromDriveCandidates(
        token: String,
        accountEmail: String?,
    ): DriveDownloadResult {
        val scopedName = driveBackupFileName(accountEmail)
        val scopedLookup = findDriveFile(token, scopedName)
        if (scopedLookup.error != null) return DriveDownloadResult(error = scopedLookup.error)
        if (scopedLookup.id != null) {
            return downloadDriveFileCandidate(token, scopedLookup.id, "Google Drive", accountEmail)
        }
        if (accountEmail == null || scopedName == LEGACY_DRIVE_BACKUP_FILE_NAME) {
            return DriveDownloadResult(reason = "No $scopedName found in Google Drive.")
        }
        // One-time migration from the legacy unowned filename. Only snapshots
        // with no account tag or the same account tag are accepted; the legacy
        // file is renamed after a successful scoped backup.
        val legacyLookup = findDriveFile(token, LEGACY_DRIVE_BACKUP_FILE_NAME)
        if (legacyLookup.error != null) return DriveDownloadResult(error = legacyLookup.error)
        val legacyId = legacyLookup.id
            ?: return DriveDownloadResult(reason = "No $scopedName found in Google Drive.")
        val legacyDownload = downloadDriveText(token, legacyId)
            ?: return DriveDownloadResult(error = "Google Drive download failed for legacy backup.")
        val parsed = parseCandidate(legacyDownload, accountEmail)
        return when {
            parsed.parsed != null -> DriveDownloadResult(
                candidate = Candidate(parsed.parsed, "Google Drive (legacy)", legacyFileId = legacyId),
                legacyFileId = legacyId,
            )
            parsed.accountMismatch -> DriveDownloadResult(
                reason = "Legacy Drive backup belongs to another Google account and was ignored.",
            )
            else -> DriveDownloadResult(
                reason = "Legacy Drive backup rejected: ${parsed.reason}",
            )
        }
    }

    private suspend fun downloadDriveFileCandidate(
        token: String,
        fileId: String,
        source: String,
        accountEmail: String?,
    ): DriveDownloadResult {
        val text = downloadDriveText(token, fileId)
            ?: return DriveDownloadResult(error = "Google Drive download failed.")
        val parsed = parseCandidate(text, accountEmail)
        return when {
            parsed.parsed != null -> DriveDownloadResult(candidate = Candidate(parsed.parsed, source))
            else -> DriveDownloadResult(reason = "Google Drive backup rejected: ${parsed.reason}")
        }
    }

    private suspend fun findDriveFile(token: String, name: String): DriveFileLookup {
        val escaped = name.replace("'", "\\'")
        val query = URLEncoder.encode("name='$escaped' and trashed=false", "UTF-8")
        val req = Request.Builder()
            .url(
                "https://www.googleapis.com/drive/v3/files" +
                    "?q=$query&orderBy=modifiedTime%20desc&fields=files(id,name)",
            )
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return when (val res = httpClient.execute(req)) {
            is VmResult.Success -> {
                val id = runCatching {
                    JSONObject(res.value).optJSONArray("files")
                        ?.optJSONObject(0)
                        ?.optString("id")
                        ?.takeIf { it.isNotBlank() }
                }.getOrNull()
                DriveFileLookup(id = id)
            }
            is VmResult.Failure -> DriveFileLookup(error = res.error.brief())
        }
    }

    private data class DriveFileLookup(
        val id: String? = null,
        val error: String? = null,
    )

    private suspend fun downloadDriveText(token: String, fileId: String): String? {
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return when (val res = httpClient.execute(req)) {
            is VmResult.Success -> res.value
            is VmResult.Failure -> null
        }
    }

    // --- merge into Room -------------------------------------------------------

    @Suppress("LongMethod")
    internal suspend fun applyParsedSnapshot(
        snapshot: ParsedChatSnapshot,
        accountEmail: String?,
    ): ApplyOutcome {
        val buckets = loadTombstoneBuckets()
        val bucketKey = tombstoneBucketKey(accountEmail)
        val bucket = buckets.getOrPut(bucketKey) { mutableMapOf() }
        for ((id, deletedAt) in snapshot.tombstones) {
            if (deletedAt > (bucket[id] ?: 0L)) bucket[id] = deletedAt
        }
        val pruned = pruneTombstones(bucket)
        buckets[bucketKey] = pruned.toMutableMap()
        saveTombstoneBuckets(buckets)

        val pending = loadPendingProjects().toMutableMap()
        for ((id, deletedAt) in pruned) {
            val local = conversationDao.getById(id) ?: continue
            if (isDeletedByTombstone(deletedAt, local.updatedAtMillis)) {
                conversationDao.deleteById(id)
                pending.remove(id)
            }
        }

        var appliedChats = 0
        var appliedMessages = 0
        for (remote in snapshot.conversations) {
            if (isDeletedByTombstone(pruned[remote.id], remote.updatedAtMillis)) continue
            val local = conversationDao.getById(remote.id)
            if (!shouldMergeRemoteConversation(local?.updatedAtMillis, remote.updatedAtMillis)) continue

            var stagedProject: String? = null
            val targetProjectId = resolveProjectId(remote.projectId, local?.projectId, remote.id, pending)
            if (remote.projectId != null && targetProjectId == null) {
                stagedProject = remote.projectId
            }
            val chat = remote.copy(projectId = targetProjectId)
            val replaceExisting = local == null || remote.updatedAtMillis > local.updatedAtMillis
            val messages = snapshot.messagesByConversation[remote.id].orEmpty()
            val tools = snapshot.toolsByConversation[remote.id].orEmpty()
            var changed = runCatching {
                conversationDao.mergeRestoredConversation(chat, messages, tools, replaceExisting)
            }.getOrElse { error ->
                VmLog.w(LogCategory.AI, TAG, "Restore failed for ${remote.id}: ${error.message}")
                -1
            }
            if (changed < 0 && stagedProject == null && chat.projectId != null) {
                // A project row disappeared between check and write: stage the link
                // instead of failing the whole conversation.
                stagedProject = chat.projectId
                changed = runCatching {
                    conversationDao.mergeRestoredConversation(
                        chat.copy(projectId = null),
                        messages,
                        tools,
                        replaceExisting,
                    )
                }.getOrElse { -1 }
            }
            if (changed < 0) continue
            if (stagedProject != null) {
                pending[remote.id] = stagedProject
            } else {
                pending.remove(remote.id)
            }
            if (replaceExisting || changed > 0) appliedChats++
            appliedMessages += changed
        }
        savePendingProjects(pending)
        val remaining = reattachPendingProjects()
        return ApplyOutcome(
            chats = appliedChats,
            messages = appliedMessages,
            malformed = snapshot.malformedConversations.size,
            pendingProjects = remaining,
        )
    }

    private suspend fun resolveProjectId(
        remoteProjectId: String?,
        localProjectId: String?,
        conversationId: String,
        pending: MutableMap<String, String>,
    ): String? {
        if (remoteProjectId != null) {
            if (conversationDao.projectCount(remoteProjectId) > 0) {
                pending.remove(conversationId)
                return remoteProjectId
            }
            return null
        }
        if (localProjectId != null && conversationDao.projectCount(localProjectId) > 0) {
            pending.remove(conversationId)
            return localProjectId
        }
        return null
    }

    /** Reattaches staged conversations whose project row now exists on this device. */
    suspend fun reattachPendingProjects(): Int {
        val pending = loadPendingProjects()
        if (pending.isEmpty()) return 0
        val remaining = mutableMapOf<String, String>()
        for ((conversationId, projectId) in pending) {
            val conversation = conversationDao.getById(conversationId)
            if (conversation == null) continue
            if (conversationDao.projectCount(projectId) > 0) {
                runCatching { conversationDao.assignProject(conversationId, projectId) }
                    .onFailure { remaining[conversationId] = projectId }
            } else {
                remaining[conversationId] = projectId
            }
        }
        savePendingProjects(remaining)
        return remaining.size
    }

    private fun loadPendingProjects(): Map<String, String> {
        val raw = pendingProjectPrefs.getString(KEY_PENDING_PROJECTS, null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = linkedMapOf<String, String>()
        obj.keys().forEach { key ->
            val value = obj.optString(key).trim()
            if (key.isNotBlank() && value.isNotBlank()) out[key] = value
        }
        return out
    }

    private fun savePendingProjects(pending: Map<String, String>) {
        val obj = JSONObject()
        pending.forEach { (id, projectId) -> obj.put(id, projectId) }
        if (pending.isEmpty()) {
            pendingProjectPrefs.edit().remove(KEY_PENDING_PROJECTS).apply()
        } else {
            pendingProjectPrefs.edit().putString(KEY_PENDING_PROJECTS, obj.toString()).apply()
        }
    }

    // --- tombstone store (account-scoped local deletion memory) ----------------

    private fun loadTombstonesForAccount(accountEmail: String?): Map<String, Long> {
        val buckets = loadTombstoneBuckets()
        val bucket = buckets[tombstoneBucketKey(accountEmail)] ?: return emptyMap()
        return pruneTombstones(bucket)
    }

    private fun loadTombstoneBuckets(): MutableMap<String, MutableMap<String, Long>> {
        val out = linkedMapOf<String, MutableMap<String, Long>>()
        val rawV2 = tombstonePrefs.getString(TOMBSTONE_KEY_V2, null)
        if (rawV2 != null) {
            val root = runCatching { JSONObject(rawV2) }.getOrNull()
            root?.keys()?.forEach { bucketKey ->
                val arr = root.optJSONArray(bucketKey) ?: return@forEach
                out[bucketKey] = parseTombstoneArray(arr)
            }
        } else {
            val legacyRaw = tombstonePrefs.getString(TOMBSTONE_KEY_LEGACY, null)
            if (legacyRaw != null) {
                val arr = runCatching { JSONArray(legacyRaw) }.getOrNull()
                if (arr != null) out[LEGACY_BUCKET] = parseTombstoneArray(arr)
            }
        }
        val legacy = out.remove(LEGACY_BUCKET)
        if (!legacy.isNullOrEmpty()) {
            val targetKey = tombstoneBucketKey(cachedAccountEmail)
            val target = out.getOrPut(targetKey) { mutableMapOf() }
            for ((id, deletedAt) in legacy) {
                if (deletedAt > (target[id] ?: 0L)) target[id] = deletedAt
            }
        }
        return out
    }

    private fun parseTombstoneArray(arr: JSONArray): MutableMap<String, Long> {
        val out = linkedMapOf<String, Long>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val deletedAt = o.optLong("deletedAtMillis", 0L)
            if (id.isNotBlank() && deletedAt > 0L && deletedAt > (out[id] ?: 0L)) {
                out[id] = deletedAt
            }
        }
        return out
    }

    private fun saveTombstoneBuckets(buckets: Map<String, Map<String, Long>>) {
        val root = JSONObject()
        buckets.forEach { (bucketKey, tombstones) ->
            val pruned = pruneTombstones(tombstones)
            if (pruned.isEmpty()) return@forEach
            val arr = JSONArray()
            pruned.forEach { (id, deletedAt) ->
                arr.put(JSONObject().apply {
                    put("id", id)
                    put("deletedAtMillis", deletedAt)
                })
            }
            root.put(bucketKey, arr)
        }
        tombstonePrefs.edit()
            .putString(TOMBSTONE_KEY_V2, root.toString())
            .remove(TOMBSTONE_KEY_LEGACY)
            .apply()
    }

    private fun pruneTombstones(tombstones: Map<String, Long>): Map<String, Long> {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MILLIS
        return tombstones.filterValues { it >= cutoff }
    }

    // --- credentials / endpoints ------------------------------------------------

    private suspend fun readHubKey(): String? {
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

    private suspend fun resolveAccountEmail(prefs: UserPreferences, driveToken: String?): String? {
        val known = normalizeAccountEmail(prefs.googleWorkspaceAccountEmail)
        if (known != null) {
            rememberAccount(known)
            return known
        }
        if (!driveToken.isNullOrBlank()) {
            val gmailEmail = (tokenManager.fetchGmailProfileEmail(driveToken, persist = true) as? VmResult.Success)?.value
            val userEmail = gmailEmail ?: (
                tokenManager.fetchUserInfoEmail(driveToken, persist = true) as? VmResult.Success
                )?.value
            val normalized = normalizeAccountEmail(userEmail)
            if (normalized != null) {
                rememberAccount(normalized)
                return normalized
            }
        }
        return null
    }

    private fun rememberAccount(email: String) {
        val normalized = normalizeAccountEmail(email) ?: return
        if (cachedAccountEmail == normalized) return
        cachedAccountEmail = normalized
        syncStatePrefs.edit().putString(KEY_ACCOUNT_EMAIL, normalized).apply()
    }

    private suspend fun isConfigured(prefs: UserPreferences): Boolean =
        !prefs.hubApiKeyCredentialId.isNullOrBlank() ||
            !prefs.googleDriveTokenCredentialId.isNullOrBlank() ||
            !prefs.googleDriveRefreshTokenCredentialId.isNullOrBlank()

    private fun SyncConfig.configured(): Boolean =
        !hubId.isNullOrBlank() || !driveId.isNullOrBlank() || !refreshId.isNullOrBlank()

    private fun normalizeHubBase(raw: String): String {
        val trimmed = raw.trim().ifBlank { UserPreferences.DEFAULT_HUB_BASE_URL }
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val root = withScheme.substringBefore("/wp-admin").substringBefore("/wp-json").removeSuffix("/")
        return "$root/wp-json/xcodes/v1"
    }

    private data class SyncConfig(
        val hubId: String?,
        val driveId: String?,
        val refreshId: String?,
        val accountEmail: String?,
        val hubBaseUrl: String,
    )

    // --- uploads ----------------------------------------------------------------

    private data class UploadOutcome(
        val ok: Boolean = false,
        val error: String? = null,
        val errorObject: VmError? = null,
    )

    private suspend fun uploadToHub(
        hubKey: String?,
        snapshotJson: String,
        accountMismatch: Boolean,
    ): UploadOutcome {
        if (hubKey.isNullOrBlank()) return UploadOutcome()
        if (accountMismatch) {
            return UploadOutcome(error = "X-Brain backup belongs to another account; upload skipped")
        }
        val prefs = preferencesRepository.preferences.first()
        val base = normalizeHubBase(prefs.hubBaseUrl)
        val req = Request.Builder()
            .url("$base/chat-history/backup")
            .header("X-VMPJ-Key", hubKey)
            .header("Authorization", "Bearer $hubKey")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(snapshotJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return when (val res = httpClient.execute(req)) {
            is VmResult.Success -> UploadOutcome(ok = true)
            is VmResult.Failure -> UploadOutcome(
                error = "X-Brain: ${res.error.brief()}",
                errorObject = res.error,
            )
        }
    }

    private suspend fun uploadToDrive(
        token: String?,
        accountEmail: String?,
        snapshotJson: String,
        tokenError: VmError?,
    ): UploadOutcome {
        if (token.isNullOrBlank()) {
            return UploadOutcome(
                error = when (tokenError) {
                    null -> null
                    else -> "Google Drive: ${tokenError.brief()}"
                },
                errorObject = tokenError,
            )
        }
        if (accountEmail == null) {
            return UploadOutcome(
                error = "Google Drive: account email unavailable; reconnect Google Workspace",
            )
        }
        val fileName = driveBackupFileName(accountEmail)
        val existing = findDriveFile(token, fileName)
        if (existing.error != null) {
            return UploadOutcome(
                error = "Google Drive: ${existing.error}",
                errorObject = tokenError,
            )
        }
        val metadata = JSONObject().apply {
            put("name", fileName)
            put("mimeType", "application/json")
        }.toString()
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addPart(metadata.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .addPart(snapshotJson.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .build()
        val uploadUrl = if (existing.id != null) {
            "https://www.googleapis.com/upload/drive/v3/files/${existing.id}?uploadType=multipart"
        } else {
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"
        }
        val req = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $token")
            .method(if (existing.id != null) "PATCH" else "POST", multipart)
            .build()
        return when (val res = httpClient.execute(req)) {
            is VmResult.Success -> UploadOutcome(ok = true)
            is VmResult.Failure -> UploadOutcome(
                error = "Google Drive: ${res.error.brief()}",
                errorObject = res.error,
            )
        }
    }

    private suspend fun claimPendingLegacyDriveFile(token: String?) {
        val legacyId = syncStatePrefs.getString(KEY_PENDING_LEGACY_CLAIM, null)?.takeIf { it.isNotBlank() }
            ?: return
        if (token.isNullOrBlank()) return
        val accountEmail = cachedAccountEmail ?: return
        val key = accountStorageKey(accountEmail) ?: return
        val renamed = "xcodes-chat-history-v1-migrated-$key.json"
        val metadata = JSONObject().apply { put("name", renamed) }.toString()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$legacyId")
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .patch(metadata.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .build()
        when (httpClient.execute(req)) {
            is VmResult.Success -> syncStatePrefs.edit().remove(KEY_PENDING_LEGACY_CLAIM).apply()
            is VmResult.Failure -> Unit
        }
    }

    private fun savePendingLegacyClaim(fileId: String) {
        syncStatePrefs.edit().putString(KEY_PENDING_LEGACY_CLAIM, fileId).apply()
    }

    // --- durable status ---------------------------------------------------------

    private fun loadPersistedStatus(): ChatSyncStatus {
        val prefs = runCatching { syncStatePrefs }.getOrNull() ?: return ChatSyncStatus()
        val state = runCatching {
            ChatSyncState.valueOf(prefs.getString(KEY_STATE, ChatSyncState.IDLE.name) ?: ChatSyncState.IDLE.name)
        }.getOrDefault(ChatSyncState.IDLE).let { if (it == ChatSyncState.SYNCING) ChatSyncState.IDLE else it }
        return ChatSyncStatus(
            state = state,
            detail = prefs.getString(KEY_DETAIL, "").orEmpty(),
            accountEmail = normalizeAccountEmail(prefs.getString(KEY_ACCOUNT_EMAIL, null)),
            lastSyncedAtMillis = prefs.getLong(KEY_LAST_SYNCED_AT, 0L),
            lastAttemptAtMillis = prefs.getLong(KEY_LAST_ATTEMPT_AT, 0L),
            conversationsCount = prefs.getInt(KEY_CHATS_COUNT, 0),
            messagesCount = prefs.getInt(KEY_MESSAGES_COUNT, 0),
            malformedCount = prefs.getInt(KEY_MALFORMED_COUNT, 0),
            pendingProjectLinks = loadPendingProjectsCount(),
            pendingChanges = prefs.getBoolean(KEY_PENDING_CHANGES, false),
            syncedToXBrain = prefs.getBoolean(KEY_SYNCED_XBRAIN, false),
            syncedToGoogleDrive = prefs.getBoolean(KEY_SYNCED_DRIVE, false),
        )
    }

    private fun loadPendingProjectsCount(): Int {
        val raw = runCatching { pendingProjectPrefs.getString(KEY_PENDING_PROJECTS, null) }.getOrNull()
            ?: return 0
        return runCatching { JSONObject(raw).length() }.getOrDefault(0)
    }

    private fun updateStatus(transform: (ChatSyncStatus) -> ChatSyncStatus) {
        synchronized(statusLock) {
            val next = transform(_status.value)
            _status.value = next
            persistStatus(next)
        }
    }

    private fun persistStatus(status: ChatSyncStatus) {
        syncStatePrefs.edit()
            .putString(KEY_STATE, status.state.name)
            .putString(KEY_DETAIL, status.detail)
            .putLong(KEY_LAST_SYNCED_AT, status.lastSyncedAtMillis)
            .putLong(KEY_LAST_ATTEMPT_AT, status.lastAttemptAtMillis)
            .putInt(KEY_CHATS_COUNT, status.conversationsCount)
            .putInt(KEY_MESSAGES_COUNT, status.messagesCount)
            .putInt(KEY_MALFORMED_COUNT, status.malformedCount)
            .putBoolean(KEY_PENDING_CHANGES, status.pendingChanges)
            .putBoolean(KEY_SYNCED_XBRAIN, status.syncedToXBrain)
            .putBoolean(KEY_SYNCED_DRIVE, status.syncedToGoogleDrive)
            .apply()
    }

    private fun lastSyncedAccountEmail(): String? =
        normalizeAccountEmail(syncStatePrefs.getString(KEY_LAST_SYNCED_ACCOUNT, null))

    private fun saveLastSyncedAccountEmail(email: String) {
        syncStatePrefs.edit().putString(KEY_LAST_SYNCED_ACCOUNT, email).apply()
    }

    private fun schedulePeriodicSync() {
        runCatching {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<ChatHistorySyncWorker>(
                PERIODIC_SYNC_HOURS,
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }.onFailure {
            VmLog.w(LogCategory.AI, TAG, "Could not schedule periodic chat sync: ${it.message}")
        }
    }

    private fun VmError.brief(): String = reason?.let { "$summary ($it)" } ?: summary

    private companion object {
        const val TAG = "ChatHistorySyncService"
        const val BACKUP_DEBOUNCE_MILLIS = 2_500L
        const val PERIODIC_SYNC_HOURS = 6L
        const val PERIODIC_WORK_NAME = "xcodes-chat-history-periodic-sync"
        const val FOREGROUND_SYNC_STALE_MILLIS = 2L * 60L * 1_000L
        const val RECONNECT_SYNC_MIN_INTERVAL_MILLIS = 15L * 1_000L
        const val TOMBSTONE_PREFS = "chat_sync_tombstones"
        const val TOMBSTONE_KEY_V2 = "deleted_conversations_v2"
        const val TOMBSTONE_KEY_LEGACY = "deleted_conversations"
        const val TOMBSTONE_TTL_MILLIS = 90L * 24 * 60 * 60 * 1000
        const val LEGACY_BUCKET = "_legacy"
        const val SYNC_STATE_PREFS = "chat_sync_state"
        const val KEY_STATE = "state"
        const val KEY_DETAIL = "detail"
        const val KEY_ACCOUNT_EMAIL = "account_email"
        const val KEY_LAST_SYNCED_AT = "last_synced_at"
        const val KEY_LAST_ATTEMPT_AT = "last_attempt_at"
        const val KEY_CHATS_COUNT = "chats_count"
        const val KEY_MESSAGES_COUNT = "messages_count"
        const val KEY_MALFORMED_COUNT = "malformed_count"
        const val KEY_PENDING_CHANGES = "pending_changes"
        const val KEY_SYNCED_XBRAIN = "synced_xbrain"
        const val KEY_SYNCED_DRIVE = "synced_drive"
        const val KEY_LAST_SYNCED_ACCOUNT = "last_synced_account"
        const val KEY_PENDING_LEGACY_CLAIM = "pending_legacy_claim"
        const val PENDING_PROJECT_PREFS = "chat_sync_pending_projects"
        const val KEY_PENDING_PROJECTS = "links"
    }
}
