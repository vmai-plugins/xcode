package digital.vmstudio.code.core.project

import digital.vmstudio.code.core.network.xserver.XServerClient
import digital.vmstudio.code.core.network.xserver.XServerHeartbeatVerifier
import digital.vmstudio.code.core.network.xserver.XServerResult
import digital.vmstudio.code.core.network.xserver.XServerTrustStore
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class XServerClusterClient @Inject constructor(
    private val xServerClient: XServerClient,
    private val trustStore: XServerTrustStore,
    private val credentialStore: SecureCredentialStore,
    private val preferencesRepository: UserPreferencesRepository,
) {

    data class XServerClusterNode(
        val nodeId: String,
        val name: String,
        val role: String,
        val protocol: String,
        val host: String,
        val port: Int,
        val tlsFingerprint: String,
        val deviceKeySha256: String,
        val batteryPercent: Int,
        val batteryCharging: Boolean,
        val availableStorageBytes: Long,
        val availableMemoryBytes: Long,
        val latenciesMillis: Long,
        val isOnline: Boolean,
    )

    suspend fun pair(host: String, pairingToken: String): XServerResult<XServerClusterNode> {
        val cleanHost = host.trim()
        val cleanToken = pairingToken.trim()
        if (cleanHost.isBlank()) return XServerResult.Failure("X-Server host is missing")
        if (cleanToken.isBlank()) return XServerResult.Failure("X-Server pairing token is missing")

        val result = discover(listOf(cleanHost), cleanToken)
        val node = when (result) {
            is XServerResult.Success -> result.value.firstOrNull()
            is XServerResult.Failure -> return result
        } ?: return XServerResult.Failure("X-Server could not be authenticated")
        if (!node.isOnline) return XServerResult.Failure("X-Server heartbeat could not be verified")

        val secret = Secret.of(cleanToken)
        val previousCredentialId = preferencesRepository.preferences.first().xServerPairingCredentialId
        val stored = try {
            credentialStore.put(SecretType.GENERIC, "X-Server Pairing Token", secret)
        } finally {
            secret.wipe()
        }
        when (stored) {
            is VmResult.Success -> {
                preferencesRepository.setXServerHost(cleanHost)
                preferencesRepository.setXServerPairingCredentialId(stored.value.id)
                previousCredentialId?.takeIf { it != stored.value.id }?.let { credentialStore.delete(it) }
            }
            is VmResult.Failure -> return XServerResult.Failure("Could not store X-Server pairing credential", stored.error.summary)
        }

        return XServerResult.Success(node)
    }

    suspend fun unpair(): XServerResult<Unit> {
        val credentialId = preferencesRepository.preferences.first().xServerPairingCredentialId
        credentialId?.let { credentialStore.delete(it) }
        preferencesRepository.setXServerHost("")
        preferencesRepository.setXServerPairingCredentialId(null)
        trustStore.forgetAll()
        return XServerResult.Success(Unit)
    }

    suspend fun storedPairingToken(): String? {
        val credentialId = preferencesRepository.preferences.first().xServerPairingCredentialId ?: return null
        return when (val result = credentialStore.read(credentialId)) {
            is VmResult.Success -> {
                try {
                    result.value.useAsString { it.trim().takeIf { token -> token.isNotBlank() } }
                } finally {
                    result.value.wipe()
                }
            }
            is VmResult.Failure -> null
        }
    }

    suspend fun discover(
        hosts: List<String>,
        pairingToken: String,
    ): XServerResult<List<XServerClusterNode>> = withContext(Dispatchers.IO) {
        if (pairingToken.isBlank()) {
            return@withContext XServerResult.Failure("X-Server pairing token is missing")
        }

        val distinctHosts = hosts.distinct()
        val nodes = mutableListOf<XServerClusterNode>()
        for (host in distinctHosts) {
            val started = System.currentTimeMillis()
            val infoResult = xServerClient.getInfo(host, pairingToken = pairingToken)
            val info = when (infoResult) {
                is XServerResult.Success -> infoResult.value
                is XServerResult.Failure -> {
                    if (distinctHosts.size == 1) return@withContext infoResult
                    continue
                }
            }
            if (info.protocol != "xserver-v1" || info.nodeId.isBlank() ||
                info.tlsFingerprint.isBlank() || info.deviceKeySha256.isBlank()
            ) {
                continue
            }

            val nodePin = if (trustStore.fingerprint(info.nodeId) == null) {
                val accepted = trustStore.trust(info.nodeId, info.tlsFingerprint)
                if (!accepted) continue
                info.tlsFingerprint
            } else {
                trustStore.fingerprint(info.nodeId)
            }

            val heartbeatResult = xServerClient.getHeartbeat(
                host,
                pairingToken = pairingToken,
                pinnedTlsSha256 = nodePin,
            )
            val heartbeat = when (heartbeatResult) {
                is XServerResult.Success -> heartbeatResult.value.takeIf { it.nodeId == info.nodeId }?.let {
                    XServerHeartbeatVerifier.verify(
                        payloadJson = it.signedPayloadJson,
                        signatureBase64 = it.signatureBase64,
                        publicKeySpkiBase64 = it.publicKeySpkiBase64,
                        expectedPublicKeySha256 = info.deviceKeySha256,
                        heartbeat = it,
                    ).getOrNull()?.heartbeat
                }
                is XServerResult.Failure -> {
                    if (distinctHosts.size == 1) return@withContext heartbeatResult
                    null
                }
            }

            nodes += XServerClusterNode(
                nodeId = info.nodeId,
                name = info.deviceName.ifBlank { info.nodeId },
                role = info.role,
                protocol = info.protocol,
                host = host,
                port = info.controlPort,
                tlsFingerprint = info.tlsFingerprint,
                deviceKeySha256 = info.deviceKeySha256,
                batteryPercent = heartbeat?.batteryPercent ?: -1,
                batteryCharging = heartbeat?.batteryCharging ?: false,
                availableStorageBytes = heartbeat?.availableStorageBytes ?: 0,
                availableMemoryBytes = heartbeat?.availableMemoryBytes ?: 0,
                latenciesMillis = System.currentTimeMillis() - started,
                isOnline = heartbeat != null,
            )
        }

        XServerResult.Success(nodes)
    }
}
