package digital.vmstudio.code.feature.connectors

import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.ConnectorCapability
import digital.vmstudio.code.core.connectors.ConnectorFieldSpec
import digital.vmstudio.code.core.connectors.ConnectorInfo
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import digital.vmstudio.code.core.connectors.google.GoogleDriveAuthorization
import digital.vmstudio.code.core.connectors.google.GoogleDriveOAuthState
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubAuthState
import kotlinx.coroutines.flow.MutableStateFlow
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.coVerify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorDetailViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }
    private val registry = mockk<ConnectorRegistry>(relaxed = true)

    private fun connector(
        id: String = "test-connector",
        initialStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED,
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
        every { status } returns initialStatus
        coEvery { status() } returns initialStatus
        coEvery { currentFieldValues() } returns emptyMap()
        coEvery { testConnection() } coAnswers {
            delay(1)
            testResult ?: ConnectorResult(true, "Connected OK")
        }
        coEvery { configure(any()) } coAnswers {
            delay(1)
            configResult ?: ConnectorResult(true, "Configured OK")
        }
        coEvery { startOneClickOAuth(any()) } coAnswers {
            delay(1)
            firstArg<(String) -> Unit>()("https://example.com/oauth")
            ConnectorResult(true, "Authorization opened")
        }
        coEvery { disconnect() } returns ConnectorResult(true, "Disconnected")
    }

    private fun viewModelFor(
        connector: Connector?,
        googleOAuth: GoogleDriveOAuthState = GoogleDriveOAuthState(),
    ): ConnectorDetailViewModel {
        every { registry.find(any()) } returns connector
        return ConnectorDetailViewModel(
            registry = registry,
            gitHubAuthCoordinator = mockk<GitHubAuthCoordinator>(relaxed = true) {
                every { state } returns MutableStateFlow(GitHubAuthState())
            },
            mcpManager = mockk(relaxed = true),
            preferencesRepository = mockk(relaxed = true) {
                every { preferences } returns MutableStateFlow(UserPreferences())
            },
            googleOAuth = googleOAuth,
        ).also { if (connector != null) it.load(connector.info.id) }
    }

    @Test
    fun `Google cancellation clears browser state and blocks premature access checks`() = runTest {
        val conn = connector(id = "google-drive")
        val oauth = GoogleDriveOAuthState()
        val vm = viewModelFor(conn, oauth)

        runCurrent()
        oauth.update(GoogleDriveAuthorization.InBrowser("https://accounts.google.com/"))
        runCurrent()
        assertEquals(ConnectorStatus.CONNECTING, vm.uiState.value.status)
        vm.testConnection()
        runCurrent()
        coVerify(exactly = 0) { conn.testConnection() }

        oauth.update(GoogleDriveAuthorization.Failed("Google authorization was cancelled."))
        runCurrent()
        assertEquals(ConnectorStatus.NOT_CONFIGURED, vm.uiState.value.status)
        assertNull(vm.uiState.value.githubVerificationUrl)
        assertEquals("Google authorization was cancelled.", vm.uiState.value.authorizationError)
    }

    @Test
    fun `a GitHub network failure preserves the saved account`() = runTest {
        val vm = viewModelFor(connector(
            id = "github",
            initialStatus = ConnectorStatus.CONNECTED,
            testResult = ConnectorResult(false, error = "No network connection"),
        ))
        runCurrent()

        vm.testConnection()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.accountConfigured)
        assertEquals("No network connection", vm.uiState.value.testResult?.error)
    }

    @Test
    fun `testConnection sets isTesting true then false and stores result`() = runTest {
        val conn = connector(testResult = ConnectorResult(true, "Connected"))
        val vm = viewModelFor(conn)

        vm.testConnection()
        runCurrent()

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
        val conn = connector(initialStatus = ConnectorStatus.CONNECTED, testResult = ConnectorResult(false, null, "Auth failed"))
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
        runCurrent()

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
        val conn = connector(initialStatus = ConnectorStatus.CONNECTED)
        val vm = viewModelFor(conn)

        coEvery { conn.disconnect() } coAnswers {
            coEvery { conn.status() } returns ConnectorStatus.NOT_CONFIGURED
            ConnectorResult(true, "Disconnected")
        }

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
        runCurrent()

        assertTrue(vm.uiState.value.isConfiguring)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isConfiguring)
        assertTrue(vm.uiState.value.configResult?.success == true)
        assertEquals("https://example.com/oauth", launchedUrl)
    }

    @Test
    fun `state reflects connector status from registry`() = runTest {
        val conn = connector(initialStatus = ConnectorStatus.CONNECTED)
        val vm = viewModelFor(conn)
        vm.load("test-connector")
        advanceUntilIdle()

        assertEquals("test-connector", vm.uiState.value.connectorId)
        assertEquals(ConnectorStatus.CONNECTED, vm.uiState.value.status)
    }

    @Test
    fun `load with unknown connector sets error`() = runTest {
        val vm = viewModelFor(null)
        vm.load("unknown")
        advanceUntilIdle()

        assertEquals("Connector 'unknown' not found.", vm.uiState.value.error)
    }
}
