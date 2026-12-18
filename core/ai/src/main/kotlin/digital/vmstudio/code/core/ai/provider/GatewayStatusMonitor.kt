package digital.vmstudio.code.core.ai.provider

import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Clean, structured gateway status for the AI chat UI.
 *
 * Never dumps source code or internal implementation details into the UI.
 * Reports connectivity, authentication, model count, latency, and diagnostics
 * as human-readable values only.
 */
@Singleton
class GatewayStatusMonitor @Inject constructor(
    private val providers: AiProviderRegistry,
    private val preferencesRepository: UserPreferencesRepository,
) {
    private val TAG = "GatewayStatusMonitor"

    private val _status = MutableStateFlow<GatewayStatus>(GatewayStatus.Unknown)
    val status: StateFlow<GatewayStatus> = _status.asStateFlow()

    private val _lastChecked = MutableStateFlow<Long>(0L)
    val lastChecked: StateFlow<Long> = _lastChecked.asStateFlow()

    private var checkJob: Job? = null

    /**
     * Checks the configured AI provider gateway and publishes a clean status.
     * Safe to call from UI; all network work happens off the main thread.
     */
    suspend fun refresh(): GatewayStatus = withContext(Dispatchers.Default) {
        val started = System.currentTimeMillis()
        val healthResult = providers.checkHealth(providers.active(), null)

        val status = when (healthResult) {
            is VmResult.Failure -> GatewayStatus.Error(
                summary = healthResult.error.summary ?: "Gateway check failed",
                reason = healthResult.error.reason,
                suggestedAction = healthResult.error.suggestedAction,
                checkedAtMillis = started,
            )
            is VmResult.Success -> {
                val health = healthResult.value
                when {
                    !health.isAvailable -> GatewayStatus.Offline(
                        kind = health.kind,
                        diagnosis = health.diagnosis,
                        checkedAtMillis = started,
                    )
                    !health.isAuthenticated -> GatewayStatus.NotAuthenticated(
                        kind = health.kind,
                        endpoint = health.endpoint,
                        diagnosis = health.diagnosis,
                        checkedAtMillis = started,
                    )
                    else -> GatewayStatus.Online(
                        kind = health.kind,
                        endpoint = health.endpoint,
                        version = health.version,
                        latencyMillis = health.latencyMillis,
                        modelCount = health.availableModels.size,
                        freeModelCount = health.freeModels.size,
                        checkedAtMillis = started,
                    )
                }
            }
        }

        _lastChecked.value = started
        _status.value = status
        VmLog.d(LogCategory.AI, TAG, "Gateway refreshed: ${status.summary}")
        status
    }

    /**
     * Starts automatic background refreshes on a fixed interval.
     * Call once from the application layer or screen ViewModel init.
     */
    fun startAutoRefresh(intervalMillis: Long = 60_000L, scope: CoroutineScope) {
        stopAutoRefresh()
        checkJob = scope.launch {
            while (isActive) {
                try {
                    refresh()
                } catch (e: Exception) {
                    _status.value = GatewayStatus.Error(
                        summary = "Gateway check error",
                        reason = e.message ?: "Unknown error",
                        suggestedAction = "Check your gateway settings and network connection.",
                        checkedAtMillis = System.currentTimeMillis(),
                    )
                }
                delay(intervalMillis)
            }
        }
    }

    fun stopAutoRefresh() {
        checkJob?.cancel()
        checkJob = null
    }
}

/**
 * All possible gateway status states.
 * Each state carries only user-visible information — never raw code.
 */
sealed class GatewayStatus {
    data class Unknown(
        val checkedAtMillis: Long = 0L,
    ) : GatewayStatus() {
        override val summary: String get() = "Gateway status unknown"
        override val reason: String? get() = null
        override val suggestedAction: String? get() = "Open AI Settings to test your gateway connection."
    }

    data class Online(
        val kind: AiProviderKind,
        val endpoint: String?,
        val version: String?,
        val latencyMillis: Long?,
        val modelCount: Int,
        val freeModelCount: Int,
        val checkedAtMillis: Long,
    ) : GatewayStatus() {
        override val summary: String get() = "Gateway online — $modelCount models available"
        override val reason: String? get() = buildString {
            append("Endpoint: ${endpoint ?: "not configured"}")
            if (latencyMillis != null) append(" · Latency: ${latencyMillis}ms")
            if (version != null) append(" · Version: $version")
            append(" · Free models: $freeModelCount")
        }
        override val suggestedAction: String? get() = null
    }

    data class Offline(
        val kind: AiProviderKind,
        val diagnosis: String?,
        val checkedAtMillis: Long,
    ) : GatewayStatus() {
        override val summary: String get() = "Gateway offline"
        override val reason: String? get() = diagnosis
        override val suggestedAction: String? get() = "Check your gateway URL and network connection."
    }

    data class NotAuthenticated(
        val kind: AiProviderKind,
        val endpoint: String?,
        val diagnosis: String?,
        val checkedAtMillis: Long,
    ) : GatewayStatus() {
        override val summary: String get() = "Gateway reachable, not authenticated"
        override val reason: String? get() = diagnosis
        override val suggestedAction: String? get() = "Enter your API key in AI Settings."
    }

    data class Error(
        val summary: String,
        val reason: String?,
        val suggestedAction: String?,
        val checkedAtMillis: Long,
    ) : GatewayStatus()

    /** User-visible summary line. */
    abstract val summary: String

    /** Optional technical reason, never raw code. */
    abstract val reason: String?

    /** Optional action the user can take. */
    abstract val suggestedAction: String?
}

/**
 * Formatted, human-readable version of when the gateway was last checked.
 */
fun GatewayStatus.checkedAtAgo(): String {
    val now = System.currentTimeMillis()
    val checked = when (this) {
        is GatewayStatus.Online -> checkedAtMillis
        is GatewayStatus.Offline -> checkedAtMillis
        is GatewayStatus.NotAuthenticated -> checkedAtMillis
        is GatewayStatus.Error -> checkedAtMillis
        is GatewayStatus.Unknown -> checkedAtMillis
    }
    val diff = now - checked
    return when {
        diff < 60_000 -> "Just now"
        diff < 3_600_000 -> "${(diff / 60_000).toInt()} minutes ago"
        diff < 86_400_000 -> "${(diff / 3_600_000).toInt()} hours ago"
        else -> "${(diff / 86_400_000).toInt()} days ago"
    }
}
