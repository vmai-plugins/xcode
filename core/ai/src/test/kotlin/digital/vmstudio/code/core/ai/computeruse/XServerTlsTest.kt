package digital.vmstudio.code.core.ai.computeruse

import java.security.MessageDigest
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerTlsTest {
    @Test fun rejectsMissingOrMalformedPinsBeforeConnecting() {
        val client = XServerComputerUseClient()
        for (pin in listOf(null, " ", "00".repeat(31), "ab".repeat(33), "zz".repeat(32), ":" + "ab".repeat(32))) {
            assertTrue(runCatching { client.buildClient(pin, "localhost", 19091) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun acceptsOnlyExactCertificateDigest() {
        assertEquals("ab".repeat(32), normalizeWorkerFingerprint(List(32) { "Ab" }.joinToString(":")))
        val leaf = byteArrayOf(1, 2, 3)
        val pin = MessageDigest.getInstance("SHA-256").digest(leaf)
        assertTrue(matchesWorkerCertificate(pin, leaf))
        assertFalse(matchesWorkerCertificate(pin, leaf + 4.toByte()))
    }

    @Test fun redirectsAreDisabled() {
        val client = XServerComputerUseClient().buildClient("ab".repeat(32), "localhost", 19091)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test fun onlyPinnedValidWorkerWithoutSanCanBypassDnsMatching() {
        val worker = HeldCertificate.Builder().commonName("X-Server").build().certificate
        val wrong = HeldCertificate.Builder().commonName("other").build().certificate
        val expired = HeldCertificate.Builder().commonName("X-Server").validityInterval(1000L, 2000L).build().certificate
        fun digest(cert: java.security.cert.X509Certificate) = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        assertTrue(verifyWorkerIdentity("worker", "worker", digest(worker), worker) { false })
        assertFalse(verifyWorkerIdentity("worker", "other", digest(worker), worker) { true })
        assertFalse(verifyWorkerIdentity("worker", "worker", digest(wrong), worker) { true })
        assertFalse(verifyWorkerIdentity("worker", "worker", digest(wrong), wrong) { true })
        assertFalse(verifyWorkerIdentity("worker", "worker", digest(expired), expired) { true })
    }

    @Test fun sanNeverFallsBackToWorkerCommonName() {
        val leaf = HeldCertificate.Builder().commonName("X-Server").addSubjectAlternativeName("worker").build().certificate
        val pin = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        assertFalse(verifyWorkerIdentity("other", "other", pin, leaf) { false })
        assertTrue(verifyWorkerIdentity("worker", "worker", pin, leaf) { true })
    }

    @Test fun clientRejectsDifferentPortBeforeConnecting() {
        val client = XServerComputerUseClient().buildClient("ab".repeat(32), "localhost", 19091)
        val request = okhttp3.Request.Builder().url("https://localhost:19092/").build()
        val failure = runCatching { client.newCall(request).execute().close() }.exceptionOrNull()
        assertTrue(failure is javax.net.ssl.SSLPeerUnverifiedException)
    }
}
