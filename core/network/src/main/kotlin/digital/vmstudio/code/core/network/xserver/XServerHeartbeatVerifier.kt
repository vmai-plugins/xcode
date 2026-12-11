package digital.vmstudio.code.core.network.xserver

import java.util.Base64
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** Pure verification boundary for X-Server signed heartbeat payloads. */
object XServerHeartbeatVerifier {

    data class VerifiedHeartbeat(
        val heartbeat: XServerHeartbeat,
        val publicKeySha256: String,
    )

    fun verify(
        payloadJson: String,
        signatureBase64: String,
        publicKeySpkiBase64: String,
        expectedPublicKeySha256: String,
        heartbeat: XServerHeartbeat,
        nowMillis: Long = System.currentTimeMillis(),
        maxAgeMillis: Long = 30_000L,
    ): Result<VerifiedHeartbeat> = runCatching {
        require(heartbeat.protocol == "xserver-v1") { "Unsupported X-Server protocol" }
        require(heartbeat.nodeId.isNotBlank()) { "Missing node ID" }
        require(heartbeat.timestampMillis > 0) { "Missing heartbeat timestamp" }
        val age = nowMillis - heartbeat.timestampMillis
        require(age in 0..maxAgeMillis) { "Heartbeat timestamp is too old or in the future" }

        val publicKeyBytes = Base64.getDecoder().decode(publicKeySpkiBase64)
        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(publicKeyBytes))

        val actualSha256 = sha256(publicKeyBytes)
        require(actualSha256 == expectedPublicKeySha256) { "Device public-key fingerprint mismatch" }

        val signatureBytes = Base64.getDecoder().decode(signatureBase64)
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(publicKey)
            update(payloadJson.toByteArray(Charsets.UTF_8))
        }
        require(signature.verify(signatureBytes)) { "Invalid X-Server heartbeat signature" }

        VerifiedHeartbeat(heartbeat, actualSha256)
    }

    private fun sha256(publicKeySpkiBytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(publicKeySpkiBytes)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }
}
