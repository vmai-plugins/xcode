package digital.vmstudio.code.feature.connectors

import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.ConnectorCapability
import digital.vmstudio.code.core.connectors.ConnectorFieldSpec
import digital.vmstudio.code.core.connectors.ConnectorInfo
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorDetailViewModelTest {
    private val registry = mockk<ConnectorRegistry>(relaxed = true)

    private fun connector(
        id: String = "test-connector",
        status: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED,
        capabilities: Set<ConnectorCapability> = emptySet(),
        configFields: List<ConnectorFieldSpec> = emptyList(),
        testResult: ConnectorResult? = null,
        configResult: ConnectorResult? = null,
    ): Connector = mockk {
        every { info } returns ConnectorInfo(
            id = id,
            name = "Test Connector",
            category = digital.vmstudio.code.core.connectors.ConnectorCategory.STORAGE,
            description = "A test connector",
            capabilities = capabilities,
            requiresConfiguration = true,
            configFields = configFields,
            primaryOAuthLabel = null,
        )
        every { this.status } returns status
        coEvery { this.status() } returns status
        coEvery { this.currentFieldValues() } returns emptyMap()
        coEvery { this.testConnection() } returns testResult ?: ConnectorResult(true, "Connected OK")
        coEvery { this.configure(any()) } returns configResult ?: ConnectorResult(true, "Configured OK")
        coEvery { this.disconnect() } returns ConnectorResult(true, "Disconnected")
    }

    private fun viewModelFor(connector: Connector): ConnectorDetailViewModel {
        every { registry.find(any()) } returns connector
        return ConnectorDetailViewModel(
            registry = registry,
            gitHubAuthCoordinator = mockk(relaxed = true),
            mcpManager = mockk(relaxed = true),
            preferencesRepository = mockk(relaxed = true),
            googleDriveOAuthState = mockk(relaxed = true),
        )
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
        val conn = connector(testResult = ConnectorResult(false, null, "Auth failed"))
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
        verify(exactly = 1) { conn.disconnect() }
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
        every { registry.find(any()) } returns null
        val vm = viewModelFor(connector())
        vm.load("unknown")
        advanceUntilIdle()

        assertEquals("Connector 'unknown' not found.", vm.uiState.value.error)
    }
}
