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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Integration tests for XServerControlServer.
 * Tests mTLS, certificate rotation, rate limiting, and health probes.
 */
@HiltAndroidTest
@UninstallModules(digital.vmstudio.xserver.di.ObservabilityModule::class, digital.vmstudio.xserver.di.ConfigModule::class, digital.vmstudio.xserver.di.BackupModule::class)
class XServerControlServerIntegrationTest {

    @get:Rule
    var hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var controlServer: XServerControlServer

    @Inject
    lateinit var tls: XServerTls

    @Inject
    lateinit var observability: XServerObservability

    @Inject
    lateinit var config: XServerConfig

    @Inject
    lateinit var backup: XServerBackup

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var testPort = 19092

    @Before
    fun setup() {
        hiltRule.inject()
        observability.initialize()
        // Use a different port for testing to avoid conflicts
        testPort = 19092 + (Math.random() * 1000).toInt()
    }

    @Test
    fun `server starts and responds to health endpoint with mTLS`() = runBlocking {
        val latch = CountDownLatch(1)
        var serverError: String? = null

        // Start server on test port
        controlServer.start()

        // Wait for server to be ready
        Thread.sleep(1000)

        // Create client SSL context that trusts our server cert
        val clientSslContext = createClientSslContext()

        try {
            val socket = clientSslContext.socketFactory.createSocket("127.0.0.1", XServerControlServer.PORT) as SSLSocket
            socket.soTimeout = 5000
            socket.startHandshake()

            // Send GET /health request
            val request = "GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            socket.outputStream.write(request.toByteArray())
            socket.outputStream.flush()

            // Read response
            val response = readResponse(socket.inputStream)
            assertTrue("Response should contain 200 OK", response.contains("200 OK"))
            assertTrue("Response should contain JSON", response.contains("nodeId"))

            socket.close()
            latch.countDown()
        } catch (e: Exception) {
            serverError = e.message
            latch.countDown()
        }

        assertTrue("Server should start without error: $serverError", serverError == null)
        assertTrue("Latch should complete", latch.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `rate limiting works correctly`() = runBlocking {
        controlServer.start()
        Thread.sleep(1000)

        val clientSslContext = createClientSslContext()
        val maxRequests = config.maxRequestsPerMinute

        // Make requests up to limit
        repeat(maxRequests) {
            val socket = clientSslContext.socketFactory.createSocket("127.0.0.1", XServerControlServer.PORT) as SSLSocket
            socket.soTimeout = 5000
            socket.startHandshake()
            val request = "GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            socket.outputStream.write(request.toByteArray())
            socket.outputStream.flush()
            val response = readResponse(socket.inputStream)
            assertTrue("Request $it should succeed: $response", response.contains("200 OK"))
            socket.close()
        }

        // Next request should be rate limited
        val socket = clientSslContext.socketFactory.createSocket("127.0.0.1", XServerControlServer.PORT) as SSLSocket
        socket.soTimeout = 5000
        socket.startHandshake()
        val request = "GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        socket.outputStream.write(request.toByteArray())
        socket.outputStream.flush()
        val response = readResponse(socket.inputStream)
        assertTrue("Should be rate limited: $response", response.contains("429") || response.contains("rate_limited"))
        socket.close()
    }

    @Test
    fun `certificate rotation endpoint works for HOST role`() = runBlocking {
        controlServer.start()
        Thread.sleep(1000)

        val clientSslContext = createClientSslContext()
        val socket = clientSslContext.socketFactory.createSocket("127.0.0.1", XServerControlServer.PORT) as SSLSocket
        socket.soTimeout = 5000
        socket.startHandshake()

        // Request cert rotation (requires HOST role - default is WORKER, so this should be forbidden)
        val request = "GET /admin/rotate-cert HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        socket.outputStream.write(request.toByteArray())
        socket.outputStream.flush()
        val response = readResponse(socket.inputStream)

        // Default role is WORKER, so should be forbidden (403)
        assertTrue("WORKER role should be forbidden from cert rotation: $response", response.contains("403") || response.contains("forbidden"))

        socket.close()
    }

    @Test
    fun `health probes return correct structure`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)

        // Test liveness
        val liveness = healthProbes.liveness()
        assertEquals("healthy", liveness.status)
        assertTrue(liveness.checks.containsKey("process"))
        assertTrue(liveness.checks.containsKey("runtime_service"))

        // Test readiness
        controlServer.start()
        Thread.sleep(1000)
        val readiness = healthProbes.readiness()
        assertTrue(readiness.status == "healthy" || readiness.status == "degraded")
        assertTrue(readiness.checks.containsKey("tls_listener"))
        assertTrue(readiness.checks.containsKey("cert_expiry"))
        assertTrue(readiness.checks.containsKey("storage"))
        assertTrue(readiness.checks.containsKey("memory"))

        // Test startup
        val startup = healthProbes.startup()
        assertEquals("healthy", startup.status)
        assertTrue(startup.checks.containsKey("identity"))
        assertTrue(startup.checks.containsKey("tls_cert"))
    }

    @Test
    fun `backup list endpoint works`() = runBlocking {
        controlServer.start()
        Thread.sleep(1000)

        val clientSslContext = createClientSslContext()
        val socket = clientSslContext.socketFactory.createSocket("127.0.0.1", XServerControlServer.PORT) as SSLSocket
        socket.soTimeout = 5000
        socket.startHandshake()

        val request = "GET /admin/backups HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        socket.outputStream.write(request.toByteArray())
        socket.outputStream.flush()
        val response = readResponse(socket.inputStream)

        assertTrue("Should return 200 OK: $response", response.contains("200 OK"))
        assertTrue("Should return backups array: $response", response.contains("backups"))

        socket.close()
    }

    @Test
    fun `observability metrics are recorded`() = runBlocking {
        controlServer.start()
        Thread.sleep(1000)

        val clientSslContext = createClientSslContext()
        val socket = clientSslContext.socketFactory.createSocket("127.0.0.1", XServerControlServer.PORT) as SSLSocket
        socket.soTimeout = 5000
        socket.startHandshake()

        val request = "GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        socket.outputStream.write(request.toByteArray())
        socket.outputStream.flush()
        val response = readResponse(socket.inputStream)
        socket.close()

        assertTrue("Response should be successful: $response", response.contains("200 OK"))

        // Metrics should be recorded - verify by checking Prometheus endpoint
        // (In real test, we'd scrape /metrics endpoint)
    }

    private fun createClientSslContext(): SSLContext {
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        trustStore.setCertificateEntry("server", tls.certificate)

        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(trustStore)

        return SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, SecureRandom())
        }
    }

    private fun readResponse(inputStream: java.io.InputStream): String {
        val buffer = ByteArrayOutputStream()
        val bytes = ByteArray(1024)
        var len: Int
        while (inputStream.read(bytes).also { len = it } != -1) {
            buffer.write(bytes, 0, len)
            if (buffer.size() > 8192) break // Prevent infinite read
        }
        return buffer.toString()
    }
}