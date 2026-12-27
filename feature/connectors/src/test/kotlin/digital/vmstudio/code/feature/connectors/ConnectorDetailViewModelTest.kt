package digital.vmstudio.code.feature.connectors

import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.ConnectorCapability
import digital.vmstudio.code.core.connectors.ConnectorFieldSpec
import digital.vmstudio.code.core.connectors.ConnectorInfo
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConnectorDetailViewModelTest {
    private val registry = mockk<ConnectorRegistry>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun connector(
        id: String = "test-connector",
        status: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED,
        capabilities: Set<ConnectorCapability> = emptySet(),
        configFields: List<ConnectorFieldSpec> = emptyList(),
        testResult: ConnectorResult? = null,
        configResult: ConnectorResult? = null,
    ): Connector {
        val connector = mockk<Connector>()
        var liveStatus = status
        every { connector.info } returns ConnectorInfo(
            id = id,
            name = "Test Connector",
            category = digital.vmstudio.code.core.connectors.ConnectorCategory.STORAGE,
            description = "A test connector",
            capabilities = capabilities,
            requiresConfiguration = true,
            configFields = configFields,
            primaryOAuthLabel = null,
        )
        every { connector.status } answers { liveStatus }
        every { connector.supportedActions() } returns emptyList()
        coEvery { connector.status() } coAnswers { liveStatus }
        coEvery { connector.currentFieldValues() } returns emptyMap()
        coEvery { connector.testConnection() } coAnswers {
            delay(1)
            testResult ?: ConnectorResult(true, "Connected OK")
        }
        coEvery { connector.configure(any()) } coAnswers {
            delay(1)
            configResult ?: ConnectorResult(true, "Configured OK")
        }
        coEvery { connector.disconnect() } coAnswers {
            liveStatus = ConnectorStatus.NOT_CONFIGURED
            ConnectorResult(true, "Disconnected")
        }
        coEvery { connector.startOneClickOAuth(any()) } coAnswers {
            delay(1)
            firstArg<(String) -> Unit>().invoke("https://example.com/oauth")
            ConnectorResult(true, "Browser opened")
        }
        return connector
    }

    private fun viewModelFor(connector: Connector): ConnectorDetailViewModel {
        every { registry.find(any()) } returns connector
        return ConnectorDetailViewModel(
            registry = registry,
            gitHubAuthCoordinator = mockk(relaxed = true),
            mcpManager = mockk(relaxed = true),
            preferencesRepository = mockk(relaxed = true),
            chatHistorySyncService = mockk(relaxed = true),
        ).apply { load(connector.info.id) }
    }

    @Test
    fun `testConnection sets isTesting true then false and stores result`() = runTest {
        val conn = connector(testResult = ConnectorResult(true, "Connected"))
        val vm = viewModelFor(conn)

        vm.testConnection()

        assertTrue(vm.uiState.value.isTesting)
        assertNull(vm.uiState.value.testResult)

        // After the coroutine completes, isTesting is false and result is stored
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isTesting)
        assertEquals("Connected", vm.uiState.value.testResult?.message)
        assertEquals(ConnectorStatus.CONNECTED, vm.uiState.value.status)
    }

    @Test
    fun `testConnection failure sets ERROR status`() = runTest {
        val conn = connector(status = ConnectorStatus.CONNECTED, testResult = ConnectorResult(false, null, "Auth failed"))
        val vm = viewModelFor(conn)

        vm.testConnection()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isTesting)
        assertEquals(ConnectorStatus.ERROR, vm.uiState.value.status)
        assertEquals("Auth failed", vm.uiState.value.testResult?.error)
    }

    @Test
    fun `configure sets isConfiguring true then false and stores result`() = runTest {
        val conn = connector(configResult = ConnectorResult(true, "Saved"))
        val vm = viewModelFor(conn)

        vm.configure(mapOf("key" to "value"))

        assertTrue(vm.uiState.value.isConfiguring)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isConfiguring)
        assertEquals("Saved", vm.uiState.value.configResult?.message)
    }

    @Test
    fun `configure failure sets ERROR status`() = runTest {
        val conn = connector(configResult = ConnectorResult(false, null, "Invalid token"))
        val vm = viewModelFor(conn)

        vm.configure(mapOf("key" to "bad"))
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isConfiguring)
        assertEquals(ConnectorStatus.ERROR, vm.uiState.value.status)
        assertEquals("Invalid token", vm.uiState.value.configResult?.error)
    }

    @Test
    fun `disconnect clears testResult and updates status`() = runTest {
        val conn = connector(status = ConnectorStatus.CONNECTED)
        val vm = viewModelFor(conn)

        vm.disconnect()
        advanceUntilIdle()

        assertEquals(ConnectorStatus.NOT_CONFIGURED, vm.uiState.value.status)
        assertNull(vm.uiState.value.testResult)
        coVerify(exactly = 1) { conn.disconnect() }
    }

    @Test
    fun `startOneClickOAuth sets isConfiguring true then false and stores result`() = runTest {
        val conn = connector()
        val vm = viewModelFor(conn)

        var launchedUrl: String? = null
        vm.startOneClickOAuth { launchedUrl = it }

        assertTrue(vm.uiState.value.isConfiguring)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isConfiguring)
        assertTrue(vm.uiState.value.configResult?.success == true)
        assertEquals("https://example.com/oauth", launchedUrl)
    }

    @Test
    fun `state reflects connector status from registry`() = runTest {
        val conn = connector(status = ConnectorStatus.CONNECTED)
        val vm = viewModelFor(conn)
        vm.load("test-connector")
        advanceUntilIdle()

        assertEquals("test-connector", vm.uiState.value.connectorId)
        assertEquals(ConnectorStatus.CONNECTED, vm.uiState.value.status)
    }

    @Test
    fun `load with unknown connector sets error`() = runTest {
        val vm = viewModelFor(connector())
        every { registry.find("unknown") } returns null
        vm.load("unknown")
        advanceUntilIdle()

        assertEquals("Connector 'unknown' not found.", vm.uiState.value.error)
    }
}
