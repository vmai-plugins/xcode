package digital.vmstudio.xserver

import java.util.UUID

internal object XServerIdentityRules {
    val allowedRoles = setOf("HOST", "WORKER", "REPLICA", "EDGE")

    fun normalizeRole(raw: String?): String =
        raw?.uppercase()?.trim()?.takeIf { it in allowedRoles } ?: "WORKER"

    fun newPairingToken(): String = UUID.randomUUID().toString().replace("-", "")

    fun newNodeId(): String = UUID.randomUUID().toString()

    fun validatePairingToken(raw: String?): Boolean =
        !raw.isNullOrBlank() && raw.length >= 32

    fun validateNodeId(raw: String?): Boolean =
        runCatching { UUID.fromString(raw?.trim()).toString() }.getOrNull() != null
}
