package digital.vmstudio.code.core.ai.computeruse

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerTlsTest {
    @Test fun rejectsMissingOrMalformedPinsBeforeConnecting() {
        val client = XServerComputerUseClient()
        for (pin in listOf(null, " ", "00".repeat(31), "ab".repeat(33), "zz".repeat(32), ":" + "ab".repeat(32))) {
            assertTrue(runCatching { client.buildClient(pin) }.exceptionOrNull() is IllegalArgumentException)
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
        val client = XServerComputerUseClient().buildClient("ab".repeat(32))
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }
}
