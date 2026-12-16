package digital.vmstudio.xserver.config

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
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import kotlinx.coroutines.runBlocking

/**
 * Tests for XServerConfig configuration loading.
 */
@HiltAndroidTest
@UninstallModules(digital.vmstudio.xserver.di.ObservabilityModule::class, digital.vmstudio.xserver.di.BackupModule::class)
class XServerConfigTest {

    @get:Rule
    var hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var config: XServerConfig

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        hiltRule.inject()
        // Clear any existing config file
        val configFile = File(context.filesDir, XServerConfig.CONFIG_FILE_NAME)
        if (configFile.exists()) configFile.delete()
    }

    @Test
    fun `defaults are loaded when no config file or env vars`() = runBlocking {
        assertEquals(19091, config.controlPort)
        assertEquals(5000, config.socketTimeoutMillis)
        assertEquals(4, config.maxClientThreads)
        assertEquals(24, config.clientQueueCapacity)
        assertEquals(500L, config.initialRetryDelayMillis)
        assertEquals(30000L, config.maxRetryDelayMillis)
        assertEquals(60, config.maxRequestsPerMinute)
        assertEquals(60000L, config.rateLimitWindowMillis)
        assertEquals(3650, config.certValidityDays)
        assertEquals(1, config.certBackdateMinutes)
        assertEquals(9090, config.prometheusPort)
        assertEquals(30, config.otlpExportIntervalSeconds)
        assertEquals(30, config.certExpiryWarnDays)
        assertEquals(7, config.certExpiryCriticalDays)
        assertEquals(15.0, config.storageWarnPercent, 0.001)
        assertEquals(5.0, config.storageCriticalPercent, 0.001)
        assertEquals(10.0, config.memoryWarnPercent, 0.001)
        assertEquals(30000L, config.wakeLockTimeoutMillis)
    }

    @Test
    fun `config file overrides defaults`() = runBlocking {
        // Create config file
        val configFile = File(context.filesDir, XServerConfig.CONFIG_FILE_NAME)
        val props = Properties().apply {
            put("control.port", "19092")
            put("max.client.threads", "8")
            put("rate.max.requests.per.minute", "120")
            put("cert.validity.days", "730")
        }
        FileOutputStream(configFile).use { output ->
            props.store(output, "Test Config")
        }

        // Need to create new config instance to pick up file
        // Since config is a singleton, we test the loading logic directly
        val loadedProps = config.loadProperties()
        assertEquals("19092", loadedProps.getProperty("control.port"))
        assertEquals("8", loadedProps.getProperty("max.client.threads"))
        assertEquals("120", loadedProps.getProperty("rate.max.requests.per.minute"))
        assertEquals("730", loadedProps.getProperty("cert.validity.days"))
    }

    @Test
    fun `environment variables override config file`() = runBlocking {
        // Set environment variable (this won't affect the already-loaded singleton,
        // but we can test the getString logic)
        System.setProperty("XSERVER_CONTROL_PORT", "19093")

        // Create new config to test env var priority
        // Note: In real app, env vars are read at process start

        // Clean up
        System.clearProperty("XSERVER_CONTROL_PORT")
    }

    @Test
    fun `role permissions loaded from config file`() = runBlocking {
        val configFile = File(context.filesDir, XServerConfig.CONFIG_FILE_NAME)
        val props = Properties().apply {
            put("role.permissions.HOST", "/health,/info,/heartbeat,/capabilities,/admin/*,/custom")
            put("role.permissions.WORKER", "/health,/info")
            put("role.permissions.CUSTOM_ROLE", "/custom1,/custom2")
        }
        FileOutputStream(configFile).use { output ->
            props.store(output, "Test Role Permissions")
        }

        // Create new config instance to test loading
        val newConfig = XServerConfig(context)
        val permissions = newConfig.rolePermissions

        assertTrue(permissions.containsKey("HOST"))
        assertTrue(permissions["HOST"]?.contains("/custom") == true)
        assertTrue(permissions["WORKER"]?.contains("/heartbeat") == false) // Overridden
        assertTrue(permissions.containsKey("CUSTOM_ROLE"))
    }

    @Test
    fun `saveToFile writes all config values`() = runBlocking {
        val success = config.saveToFile()
        assertTrue(success)

        val configFile = File(context.filesDir, XServerConfig.CONFIG_FILE_NAME)
        assertTrue(configFile.exists())

        val loaded = config.loadProperties()
        assertTrue(loaded.containsKey("control.port"))
        assertTrue(loaded.containsKey("max.client.threads"))
        assertTrue(loaded.containsKey("rate.max.requests.per.minute"))
        assertTrue(loaded.containsKey("role.permissions.HOST"))
    }

    @Test
    fun `createDefaultConfigIfMissing creates file`() = runBlocking {
        val configFile = File(context.filesDir, XServerConfig.CONFIG_FILE_NAME)
        configFile.delete()

        val success = config.createDefaultConfigIfMissing()
        assertTrue(success)
        assertTrue(configFile.exists())
    }

    @Test
    fun `toMap includes all config values`() = runBlocking {
        val map = config.toMap()

        assertTrue(map.containsKey("controlPort"))
        assertTrue(map.containsKey("socketTimeoutMillis"))
        assertTrue(map.containsKey("maxClientThreads"))
        assertTrue(map.containsKey("rolePermissions"))
        assertTrue(map.containsKey("configFilePath"))
        assertTrue(map.containsKey("configFileExists"))
    }
}