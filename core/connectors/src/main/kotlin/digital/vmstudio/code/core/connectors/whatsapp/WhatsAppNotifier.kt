package digital.vmstudio.code.core.connectors.whatsapp

import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends WhatsApp messages for events the user cares about — agent runs finishing,
 * failing, or being blocked on approval.
 *
 * This is the bridge between everything else in the app and the Evolution API. The
 * HTTP client ([EvolutionApiClient]) and the connector ([EvolutionApiConnector])
 * only know how to talk to the server; nothing told them *what* to say or *when*
 * to say it, which is why WhatsApp was configured but stayed silent.
 *
 * Every send is best-effort and never throws. A chat that fails because WhatsApp is
 * unreachable must not take the agent run it is announcing down with it, and a user
 * who never configured Evolution API must not see an error about it.
 *
 * When a run ends with a credential problem rather than a network problem, the
 * failure is remembered so the same broken configuration is not retried on every
 * subsequent completion for the lifetime of the process.
 */
@Singleton
class WhatsAppNotifier @Inject constructor(
    private val evolutionClient: EvolutionApiClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) {

    /**
     * True once a send has failed for a reason configuration changes would fix.
     *
     * Without this, every completed agent run re-reads the same unconfigured
     * preference store, re-fetches the same missing credential, and re-attempts the
     * same HTTP call — three wasted operations per completion, on a path that also
     * runs in a foreground service.
     */
    @Volatile
    private var unconfiguredReason: String? = null

    /**
     * Clears the cached "not configured" verdict so the next send re-reads the store.
     *
     * Only [EvolutionApiConnector.configure] needs to call this: it is the one place
     * that can make the app configured again within a single process, and without
     * this a user who fills in the connector settings would still get silence from
     * an earlier failed lookup until the app was restarted.
     *
     * Plain assignment rather than a lock: the value is a single reference, writes
     * come from one call site, and a store that is a few milliseconds stale costs one
     * skipped notification on a path where notifications are best-effort anyway.
     */
    fun resetUnconfiguredCache() {
        unconfiguredReason = null
    }

    /**
     * Announces a finished agent run.
     *
     * @param destination  Phone number in international format without `+`, e.g. `919876543210`.
     *   When null, the number configured in settings is used.
     * @param projectName  Short label for the conversation or project.
     * @param outcome      Human-readable result, e.g. "Completed" or "Failed".
     * @param detail       Optional extra line — the error text or a summary.
     */
    suspend fun notifyAgentRun(
        destination: String? = null,
        projectName: String,
        outcome: String,
        detail: String? = null,
    ): Boolean {
        val text = buildMessage(projectName, outcome, detail)
        return send(destination, text, context = "agent run")
    }

    /** Raw send for any caller that already has its text and destination. */
    suspend fun notifyCustom(destination: String?, text: String): Boolean =
        send(destination, text, context = "custom")

    /**
     * Sends [text], or returns false when WhatsApp is not usable.
     *
     * Resolves the configuration once, then does the work on the IO dispatcher the
     * HTTP client already uses, so the caller's thread is never held by a network call.
     */
    private suspend fun send(destination: String?, text: String, context: String): Boolean {
        if (unconfiguredReason != null) return false

        val prefs = preferencesRepository.preferences.first()
        val reason = configurationProblem(prefs)
        if (reason != null) {
            unconfiguredReason = reason
            VmLog.d(LogCategory.NETWORK, TAG, "WhatsApp not configured ($reason); skipping $context notification")
            return false
        }

        if (!prefs.evolutionApiNotificationsEnabled) {
            VmLog.d(LogCategory.NETWORK, TAG, "WhatsApp notifications disabled; skipping $context notification")
            return false
        }

        val recipient = destination?.trim()?.takeIf { it.isNotEmpty() }
            ?: prefs.evolutionApiRecipientNumber?.trim()?.takeIf { it.isNotEmpty() }
        if (recipient == null) {
            // A missing per-call destination with no default configured is a caller
            // bug, not a WhatsApp misconfiguration, so it is not cached.
            VmLog.w(LogCategory.NETWORK, TAG, "No recipient for $context WhatsApp notification")
            return false
        }

        val numericRecipient = normalizeNumber(recipient)
        if (numericRecipient == null) {
            VmLog.w(LogCategory.NETWORK, TAG, "Recipient for $context WhatsApp notification is not a usable number")
            return false
        }

        val credentialId = prefs.evolutionApiKeyCredentialId ?: return false
        val secret = when (val read = credentialStore.read(credentialId)) {
            is VmResult.Failure -> {
                VmLog.w(LogCategory.NETWORK, TAG, "Stored Evolution API key unreadable; skipping $context")
                return false
            }
            is VmResult.Success -> read.value
        }

        val apiKey = try {
            secret.useAsString { it.trim() }.takeIf { it.isNotBlank() }
        } finally {
            secret.wipe()
        } ?: run {
            VmLog.w(LogCategory.NETWORK, TAG, "Stored Evolution API key is empty; skipping $context")
            return false
        }

        val config = EvolutionConfig(
            baseUrl = prefs.evolutionApiBaseUrl,
            apiKey = apiKey,
            instance = prefs.evolutionApiInstance.orEmpty(),
            recipientNumber = numericRecipient,
        )

        return when (val result = evolutionClient.sendText(config = config, number = numericRecipient, text = text)) {
            is VmResult.Success -> {
                VmLog.d(LogCategory.NETWORK, TAG, "$context WhatsApp notification sent to $numericRecipient")
                true
            }
            is VmResult.Failure -> {
                VmLog.w(
                    LogCategory.NETWORK,
                    TAG,
                    "$context WhatsApp notification failed: ${result.error.displayText()}",
                )
                false
            }
        }
    }

    /**
     * What is missing from the configuration, or null when it is complete.
     *
     * Kept as a pure function so the check can be reasoned about (and, if wanted,
     * tested) without a network round-trip or a credential store.
     */
    private fun configurationProblem(prefs: UserPreferences): String? = when {
        prefs.evolutionApiBaseUrl.isBlank() -> "base URL"
        prefs.evolutionApiInstance.isNullOrBlank() -> "instance name"
        prefs.evolutionApiKeyCredentialId.isNullOrBlank() -> "API key credential"
        else -> null
    }

    /**
     * Strips formatting a messaging API cannot use and validates the result.
     *
     * WhatsApp numbers are dial strings, not phone numbers: no `+`, no spaces, no
     * dashes, and country code included. A number that survives stripping but is
     * not all digits is rejected rather than sent, because Evolution API accepts
     * whatever it is given and a rejected request there looks identical from the
     * app to a number that simply did not answer.
     */
    internal fun normalizeNumber(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return digits.takeIf { it.length in MIN_NUMBER_LENGTH..MAX_NUMBER_LENGTH }
    }

    private fun buildMessage(projectName: String, outcome: String, detail: String?): String = buildString {
        append("🤖 *X-Codes Agent*\n")
        append("📁 ").append(projectName).append('\n')
        append("📊 ").append(outcome)
        if (!detail.isNullOrBlank()) {
            append('\n').append(detail)
        }
    }

    private companion object {
        const val TAG = "WhatsAppNotifier"
        const val MIN_NUMBER_LENGTH = 8
        const val MAX_NUMBER_LENGTH = 15
    }
}
