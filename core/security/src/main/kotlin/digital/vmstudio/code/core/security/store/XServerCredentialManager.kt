package digital.vmstudio.code.core.security.store

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stores the worker phone's X-Server pairing token (shown in the X-Server
 * app on Realme) so X-Codes can call its TLS control API — health checks
 * and remote runtime start/stop — without asking on every tap.
 */
@Singleton
class XServerCredentialManager @Inject constructor(
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) {
    private val mutex = Mutex()

    suspend fun hasToken(): Boolean =
        preferencesRepository.preferences.first().xServerPairingCredentialId != null

    suspend fun readToken(): VmResult<String?> = mutex.withLock {
        val credentialId = preferencesRepository.preferences.first().xServerPairingCredentialId
            ?: return@withLock VmResult.Success(null)
        when (val res = credentialStore.read(credentialId)) {
            is VmResult.Success -> VmResult.Success(res.value.useAsString { it })
            is VmResult.Failure -> VmResult.Failure(res.error)
        }
    }

    suspend fun storeToken(token: String): VmResult<Unit> = mutex.withLock {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            return@withLock VmResult.Failure(VmError.Validation("X-Server pairing token cannot be empty"))
        }
        val previousId = preferencesRepository.preferences.first().xServerPairingCredentialId
        val secret = Secret.of(trimmed)
        try {
            when (val stored = credentialStore.put(
                type = SecretType.XSERVER_PAIRING_TOKEN,
                label = "X-Server worker pairing token",
                secret = secret,
            )) {
                is VmResult.Success -> {
                    preferencesRepository.setXServerPairingCredentialId(stored.value.id)
                    if (previousId != null && previousId != stored.value.id) {
                        credentialStore.delete(previousId)
                    }
                    VmResult.Success(Unit)
                }
                is VmResult.Failure -> stored
            }
        } finally {
            secret.wipe()
        }
    }
}
