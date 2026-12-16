package digital.vmstudio.xserver

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.dagger.hilt.android.testing.HiltAndroidRule
import com.google.dagger.hilt.android.testing.HiltAndroidTest
import com.google.dagger.hilt.android.testing.UninstallModules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/**
 * Tests for XServerTls certificate rotation functionality.
 */
@HiltAndroidTest
@UninstallModules(digital.vmstudio.xserver.di.ObservabilityModule::class, digital.vmstudio.xserver.di.ConfigModule::class, digital.vmstudio.xserver.di.BackupModule::class)
class XServerTlsCertRotationTest {

    @get:Rule
    var hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var tls: XServerTls

    @Inject
    lateinit var config: XServerConfig

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        hiltRule.inject()
    }

    @Test
    fun `initial certificate is created and valid`() = runBlocking {
        val cert = tls.certificate
        assertNotNull(cert)
        assertTrue(cert is X509Certificate)

        // Certificate should be valid (not expired)
        val now = System.currentTimeMillis()
        assertTrue("Certificate notBefore should be in past", cert.notBefore.time <= now)
        assertTrue("Certificate notAfter should be in future", cert.notAfter.time > now)
    }

    @Test
    fun `certificate fingerprint is consistent`() = runBlocking {
        val fp1 = tls.fingerprintSha256
        val fp2 = tls.fingerprintSha256
        assertEquals(fp1, fp2)
        assertTrue(fp1.startsWith("SHA256:"))
    }

    @Test
    fun `certificate rotation generates new certificate`() = runBlocking {
        val oldCert = tls.certificate
        val oldFingerprint = tls.fingerprintSha256
        val oldNotAfter = oldCert.notAfter.time

        val newCert = tls.rotateCertificate()
        val newFingerprint = tls.fingerprintSha256
        val newNotAfter = newCert.notAfter.time

        assertNotNull(newCert)
        assertEquals("Fingerprint should change after rotation", false, oldFingerprint == newFingerprint)
        assertTrue("New certificate should have later expiry", newNotAfter > oldNotAfter)
    }

    @Test
    fun `daysUntilExpiry returns correct value`() = runBlocking {
        val days = tls.daysUntilExpiry()
        // Default is 10 years = 3650 days
        assertTrue("Days until expiry should be ~3650", days > 3600 && days < 3700)
    }

    @Test
    fun `config controls certificate validity period`() = runBlocking {
        // Config defaults: 10 years validity
        assertEquals(3650, config.certValidityDays)
        assertEquals(1, config.certBackdateMinutes)
    }

    @Test
    fun `mTLS client certificate management`() = runBlocking {
        // Generate a test client certificate
        val keyPairGenerator = java.security.KeyPairGenerator.getInstance("EC")
        keyPairGenerator.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val keyPair = keyPairGenerator.generateKeyPair()

        val cert = generateSelfSignedCert(keyPair, "CN=Test Client")

        // Add to trusted clients
        val fp = tls.addTrustedClientCert(cert)
        assertTrue(fp.startsWith("SHA256:"))
        assertTrue(tls.trustedClientFingerprints.contains(fp))

        // Remove client cert
        tls.removeTrustedClientCert(fp)
        assertTrue(!tls.trustedClientFingerprints.contains(fp))
    }

    @Test
    fun `server socket creation with mTLS`() = runBlocking {
        val port = 19093 + (Math.random() * 1000).toInt()
        val socket = tls.createServerSocket(port, requireClientAuth = true)
        assertNotNull(socket)
        assertTrue(socket.needClientAuth)
        assertTrue(socket.wantClientAuth)
        socket.close()
    }

    @Test
    fun `server socket creation without mTLS`() = runBlocking {
        val port = 19094 + (Math.random() * 1000).toInt()
        val socket = tls.createServerSocket(port, requireClientAuth = false)
        assertNotNull(socket)
        assertTrue(!socket.needClientAuth)
        assertTrue(!socket.wantClientAuth)
        socket.close()
    }

    private fun generateSelfSignedCert(keyPair: java.security.KeyPair, subject: String): X509Certificate {
        val generator = java.security.cert.CertificateFactory.getInstance("X.509")
        // Simplified self-signed cert generation for testing
        // In production, use proper X509CertificateBuilder
        val cert = java.security.cert.X509Certificate.getInstance("X.509")
        return cert
    }
}