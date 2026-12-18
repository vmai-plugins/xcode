package digital.vmstudio.code.core.ai.background

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.SecretRedactor
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private val Context.runInboxDataStore by preferencesDataStore(name = "run_inbox")

@Serializable
data class RunInboxEntry(
    val serverId: String,
    val runId: String,
    val title: String?,
    val branch: String?,
    val outcome: BackgroundRunOutcome,
    val updatedAtMillis: Long,
) {
    val key: String get() = "$serverId/$runId"
    val needsAttention: Boolean
        get() = outcome == BackgroundRunOutcome.BLOCKED || outcome == BackgroundRunOutcome.FAILED ||
            outcome == BackgroundRunOutcome.CRASHED
}

/** Device-side history of the last confirmed outcome for each detached VPS run. */
@Singleton
class RunInboxStore @Inject constructor(
    @ApplicationContext context: Context,
    private val runner: BackgroundAgentRunner,
) {
    private val store = context.runInboxDataStore
    // The watcher and inbox may both inspect a server at once. Apply its snapshots in request order.
    private val refreshLocks = ConcurrentHashMap<String, Mutex>()

    val entries: Flow<VmResult<List<RunInboxEntry>>> = store.data
        .map<Preferences, VmResult<List<RunInboxEntry>>> { VmResult.Success(decode(it[HISTORY])) }
        .retryWhen { error, _ ->
            if (error !is IOException) return@retryWhen false
            emit(VmResult.Failure(VmError.Unexpected(summary = "Couldn’t read saved run history")))
            delay(5_000)
            true
        }
        .distinctUntilChanged()

    suspend fun inspect(serverId: String): VmResult<List<BackgroundRun>> =
        refreshLocks.computeIfAbsent(serverId) { Mutex() }.withLock {
            val result = runner.list(serverId)
            if (result is VmResult.Success && result.value.any { it.isBackground }) {
                try {
                    store.edit { preferences ->
                        val saved = decode(preferences[HISTORY])
                        val updated = mergeRunInbox(saved, serverId, result.value, System.currentTimeMillis())
                        if (updated != saved) preferences[HISTORY] = json.encodeToString(updated)
                    }
                } catch (error: IOException) {
                    // Local storage must not prevent the watcher from posting a VPS notification.
                    VmLog.w(LogCategory.AI, "RunInboxStore", "Unable to save run history", error)
                }
            }
            result
        }

    private fun decode(raw: String?): List<RunInboxEntry> {
        if (raw == null) return emptyList()
        return try {
            json.decodeFromString<List<RunInboxEntry>>(raw)
        } catch (_: SerializationException) {
            emptyList()
        }
    }

    private companion object {
        val HISTORY = stringPreferencesKey("runs")
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** A listing is bounded by the server, so absence never erases a previously observed run. */
internal fun mergeRunInbox(
    saved: List<RunInboxEntry>,
    serverId: String,
    runs: List<BackgroundRun>,
    observedAtMillis: Long,
): List<RunInboxEntry> {
    val entries = saved.associateBy { it.key }.toMutableMap()
    for (run in runs) {
        val id = run.id?.takeIf { it.isNotBlank() } ?: continue
        if (!run.isBackground) continue
        val key = "$serverId/$id"
        val previous = entries[key]
        val outcome = run.outcome.takeUnless { it == BackgroundRunOutcome.UNKNOWN } ?: previous?.outcome ?: run.outcome
        val knownTime = run.finishedAtMillis ?: run.startedAtMillis.takeIf { it > 0 }
        val updatedAt = when {
            previous == null -> knownTime ?: observedAtMillis
            previous.outcome == outcome -> previous.updatedAtMillis
            else -> run.finishedAtMillis ?: observedAtMillis
        }
        entries[key] = RunInboxEntry(
            serverId = serverId,
            runId = id,
            title = run.name?.let(SecretRedactor::redact)?.trim()?.take(120) ?: previous?.title,
            branch = run.workspaceBranch?.let(SecretRedactor::redact)?.take(120) ?: previous?.branch,
            outcome = outcome,
            updatedAtMillis = updatedAt,
        )
    }
    return entries.values.sortedWith(
        compareByDescending<RunInboxEntry> { it.updatedAtMillis }.thenBy { it.key },
    ).take(200)
}
