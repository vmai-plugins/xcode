package digital.vmstudio.code.core.ai.omniroute.agent

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.runCatching
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** A proposed tool call held pending a human decision under HITL policy enforcement. */
@Serializable
data class ToolApprovalRequest(
    val id: String,
    val toolName: String,
    val summary: String,
    val affectedPath: String?,
    val argumentsJson: String,
    val timestampMillis: Long = System.currentTimeMillis(),
) {
    val isFileChange: Boolean get() =
        toolName.lowercase() in setOf("edit", "multiedit", "write", "notebookedit", "write_file", "edit_file")

    /** Serializes to JSON for DataStore persistence. */
    fun toSerializedString(): String =
        Json.encodeToString(this)

    /** Deserializes from JSON. Returns null if malformed. */
    companion object {
        fun fromSerializedString(raw: String): ToolApprovalRequest? =
            runCatching { Json.decodeFromString<ToolApprovalRequest>(raw) }.getOrNull()
    }
}

/**
 * Gate interface for Human-in-the-Loop tool approvals.
 *
 * Supports multiple concurrent pending requests. Each request gets its own ID,
 * allowing the UI to approve/reject independently. Pending state is persisted
 * to DataStore so the UI can recover if the process is killed while waiting
 * for user approval.
 */
interface ToolApprovalGate {
    val pending: StateFlow<Map<String, ToolApprovalRequest>>

    /** Suspends until the user decides. Returns true when approved, false when rejected or timed out. */
    suspend fun request(request: ToolApprovalRequest): Boolean

    /** Called by the UI. Resolves the request with the given ID, returning true if found. */
    fun resolve(id: String, approved: Boolean): Boolean

    /** Denies all outstanding requests, e.g. on shutdown/screen dismiss. */
    fun denyAllPending()

    /** Persists a pending request to DataStore for recovery across process death. */
    suspend fun persistPending(request: ToolApprovalRequest)

    /** Clears the persisted pending request(s). */
    suspend fun clearPersisted()

    /** Loads any persisted pending request(s) from DataStore. */
    suspend fun loadPersisted(): Map<String, ToolApprovalRequest>
}

private val Context.toolApprovalDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "tool_approval_gate",
)

@Singleton
class DefaultToolApprovalGate @Inject constructor(
    @ApplicationContext private val context: Context,
) : ToolApprovalGate {

    private val dataStore: DataStore<Preferences>
        get() = context.toolApprovalDataStore

    private val _pending = MutableStateFlow<Map<String, ToolApprovalRequest>>(emptyMap())
    override val pending: StateFlow<Map<String, ToolApprovalRequest>> = _pending.asStateFlow()

    private val mutex = Mutex()
    private val outstanding = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    companion object {
        private const val APPROVAL_TIMEOUT_MS = 180_000L // 3 minutes
        private const val KEY_PENDING_REQUESTS = "pending_tool_approval_requests"
    }

    override suspend fun request(request: ToolApprovalRequest): Boolean {
        val decision = CompletableDeferred<Boolean>()

        mutex.withLock {
            _pending.value = _pending.value + (request.id to request)
            outstanding[request.id] = decision
        }

        // Persist for recovery across process death
        persistPending(request)

        return try {
            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) {
                decision.await()
            } ?: false
        } finally {
            mutex.withLock {
                _pending.value = _pending.value - request.id
                outstanding.remove(request.id)
            }
            // Remove only this request from persistence once resolved
            removePersisted(request.id)
        }
    }

    override fun resolve(id: String, approved: Boolean): Boolean {
        val decision = outstanding[id] ?: return false
        decision.complete(approved)
        return true
    }

    override fun denyAllPending() {
        outstanding.forEach { (_, decision) ->
            decision.complete(false)
        }
        outstanding.clear()
        _pending.value = emptyMap()
    }

    override suspend fun persistPending(request: ToolApprovalRequest) {
        runCatching {
            val existing = dataStore.data.first()[stringSetPreferencesKey(KEY_PENDING_REQUESTS)] ?: emptySet()
            val updated = existing + request.toSerializedString()
            dataStore.edit { preferences ->
                preferences[stringSetPreferencesKey(KEY_PENDING_REQUESTS)] = updated
            }
        }
    }

    private suspend fun removePersisted(requestId: String) {
        runCatching {
            val existing = dataStore.data.first()[stringSetPreferencesKey(KEY_PENDING_REQUESTS)] ?: emptySet()
            val updated = existing.filterNot { raw ->
                ToolApprovalRequest.fromSerializedString(raw)?.id == requestId
            }.toSet()
            dataStore.edit { preferences ->
                preferences[stringSetPreferencesKey(KEY_PENDING_REQUESTS)] = updated
            }
        }
    }

    override suspend fun clearPersisted() {
        dataStore.edit { preferences ->
            preferences[stringSetPreferencesKey(KEY_PENDING_REQUESTS)] = emptySet()
        }
    }

    override suspend fun loadPersisted(): Map<String, ToolApprovalRequest> {
        val serialized = dataStore.data.first()[stringSetPreferencesKey(KEY_PENDING_REQUESTS)] ?: emptySet()
        return serialized.mapNotNull { raw ->
            ToolApprovalRequest.fromSerializedString(raw)?.takeIf { !it.isStale() }
        }.associateBy { it.id }
    }

    /** True if this request is older than [STALE_THRESHOLD_MS] and should not be auto-restored. */
    private fun ToolApprovalRequest.isStale(): Boolean {
        val STALE_THRESHOLD_MS = 24L * 60 * 60 * 1000 // 24 hours
        return System.currentTimeMillis() - timestampMillis > STALE_THRESHOLD_MS
    }
}

