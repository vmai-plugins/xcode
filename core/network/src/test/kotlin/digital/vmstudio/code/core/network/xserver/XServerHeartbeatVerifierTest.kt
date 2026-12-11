package digital.vmstudio.code.core.network.xserver

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.security.KeyFactory

class XServerHeartbeatVerifierTest {

    @Test
    fun `valid heartbeat signature is accepted`() {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()

        val payload = "{\"protocol\":\"xserver-v1\",\"nodeId\":\"node-1\",\"timestampMillis\":1000}"
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(payload.toByteArray(Charsets.UTF_8))
        }.sign()

        val publicKeyBytes = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(pair.public.encoded))
            .encoded
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(publicKeyBytes)
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        val heartbeat = XServerHeartbeat(
            protocol = "xserver-v1",
            nodeId = "node-1",
            timestampMillis = 1000,
        )

        val result = XServerHeartbeatVerifier.verify(
            payloadJson = payload,
            signatureBase64 = Base64.getEncoder().encodeToString(signature),
            publicKeySpkiBase64 = Base64.getEncoder().encodeToString(publicKeyBytes),
            expectedPublicKeySha256 = fingerprint,
            heartbeat = heartbeat,
            nowMillis = 1500,
        )

        assertTrue(result.exceptionOrNull()?.toString().orEmpty(), result.isSuccess)
    }

    @Test
    fun `stale heartbeat signature is rejected`() {
        val heartbeat = XServerHeartbeat(
            protocol = "xserver-v1",
            nodeId = "node-1",
            timestampMillis = 1,
        )

        val result = XServerHeartbeatVerifier.verify(
            payloadJson = "{}",
            signatureBase64 = "",
            publicKeySpkiBase64 = "",
            expectedPublicKeySha256 = "",
            heartbeat = heartbeat,
            nowMillis = 100_000,
        )

        assertTrue(result.isFailure)
    }
}
