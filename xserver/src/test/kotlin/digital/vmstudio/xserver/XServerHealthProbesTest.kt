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
import kotlinx.coroutines.runBlocking

/**
 * Unit tests for XServerHealthProbes.
 */
@HiltAndroidTest
@UninstallModules(digital.vmstudio.xserver.di.ObservabilityModule::class, digital.vmstudio.xserver.di.ConfigModule::class, digital.vmstudio.xserver.di.BackupModule::class)
class XServerHealthProbesTest {

    @get:Rule
    var hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var observability: XServerObservability

    @Inject
    lateinit var controlServer: XServerControlServer

    @Inject
    lateinit var tls: XServerTls

    @Inject
    lateinit var config: XServerConfig

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        hiltRule.inject()
        observability.initialize()
    }

    @Test
    fun `liveness probe returns healthy when process running`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        val result = healthProbes.liveness()

        assertEquals("healthy", result.status)
        assertTrue(result.checks.containsKey("process"))
        assertEquals("pass", result.checks["process"]?.status)
        assertTrue(result.checks.containsKey("runtime_service"))
    }

    @Test
    fun `readiness probe returns unhealthy when TLS not ready`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        // Don't start control server - TLS should not be ready
        val result = healthProbes.readiness()

        assertEquals("unhealthy", result.status)
        assertEquals("fail", result.checks["tls_listener"]?.status)
    }

    @Test
    fun `readiness probe returns healthy when TLS ready`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        controlServer.start()
        Thread.sleep(1000)

        val result = healthProbes.readiness()

        assertTrue(result.status == "healthy" || result.status == "degraded")
        assertEquals("pass", result.checks["tls_listener"]?.status)
        assertTrue(result.checks.containsKey("cert_expiry"))
        assertTrue(result.checks.containsKey("storage"))
        assertTrue(result.checks.containsKey("memory"))
    }

    @Test
    fun `startup probe returns healthy when identity and cert valid`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        val result = healthProbes.startup()

        assertEquals("healthy", result.status)
        assertEquals("pass", result.checks["identity"]?.status)
        assertEquals("pass", result.checks["tls_cert"]?.status)
    }

    @Test
    fun `cert expiry check uses config thresholds`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        val result = healthProbes.readiness()
        val certCheck = result.checks["cert_expiry"]

        assertNotNull(certCheck)
        // Certificate should be valid for 10 years by default
        assertEquals("pass", certCheck?.status)
        assertTrue(certCheck?.details?.get("days_left") is Long)
        val daysLeft = certCheck?.details?.get("days_left") as Long
        assertTrue("Certificate should be valid for many days", daysLeft > 365)
    }

    @Test
    fun `storage check uses config thresholds`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        val result = healthProbes.readiness()
        val storageCheck = result.checks["storage"]

        assertNotNull(storageCheck)
        assertTrue(storageCheck?.status == "pass" || storageCheck?.status == "warn")
        assertTrue(storageCheck?.details?.get("free_percent") is Double)
    }

    @Test
    fun `memory check uses config threshold`() = runBlocking {
        val healthProbes = digital.vmstudio.xserver.observability.XServerHealthProbes(observability, controlServer, tls, config)
        val result = healthProbes.readiness()
        val memoryCheck = result.checks["memory"]

        assertNotNull(memoryCheck)
        assertEquals("pass", memoryCheck?.status)
        assertTrue(memoryCheck?.details?.get("free_percent") is Double)
    }
}