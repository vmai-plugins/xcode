package digital.vmstudio.code.feature.servers

import androidx.lifecycle.SavedStateHandle
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.entity.SshAuthMethod
import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.ssh.connection.SshConnectionManager
import digital.vmstudio.code.core.ssh.model.Server
import digital.vmstudio.code.core.ssh.model.ServerDraft
import digital.vmstudio.code.core.ssh.model.ServerField
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.coVerify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerEditViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val validDraft = ServerDraft(
        name = "Test Server",
        host = "203.0.113.10",
        username = "deploy",
        authMethod = SshAuthMethod.PASSWORD,
        password = "test-password",
    )

    private lateinit var serverRepository: ServerRepository
    private lateinit var connectionManager: SshConnectionManager
    private lateinit var viewModel: ServerEditViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        serverRepository = mockk(relaxed = true)
        connectionManager = mockk(relaxed = true)
        viewModel = ServerEditViewModel(
            serverRepository = serverRepository,
            connectionManager = connectionManager,
            savedStateHandle = SavedStateHandle(),
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `setName updates draft and clears saveError`() {
        viewModel.setName("Renamed")
        assertEquals("Renamed", viewModel.uiState.value.draft.name)
        assertNull(viewModel.uiState.value.saveError)
    }

    @Test
    fun `setHost updates draft`() {
        viewModel.setHost("192.168.1.50")
        assertEquals("192.168.1.50", viewModel.uiState.value.draft.host)
    }

    @Test
    fun `setPort filters non-digits`() {
        viewModel.setPort("22abc")
        assertEquals("22", viewModel.uiState.value.draft.port)
    }

    @Test
    fun `setUsername updates draft`() {
        viewModel.setUsername("deploy")
        assertEquals("deploy", viewModel.uiState.value.draft.username)
    }

    @Test
    fun `setAuthMethod resets retained secret when switching`() {
        viewModel.setAuthMethod(SshAuthMethod.PRIVATE_KEY)
        assertEquals(SshAuthMethod.PRIVATE_KEY, viewModel.uiState.value.draft.authMethod)
        assertFalse(viewModel.uiState.value.draft.retainExistingSecret)
    }

    @Test
    fun `setPrivateKey updates draft`() {
        viewModel.setPrivateKey("-----BEGIN " + "OPENSSH PRIVATE KEY-----")
        assertTrue(viewModel.uiState.value.draft.privateKeyPem.startsWith("-----BEGIN"))
        assertFalse(viewModel.uiState.value.draft.retainExistingSecret)
    }

    @Test
    fun `setEnvironment updates draft`() {
        viewModel.setEnvironment(ServerEnvironment.PRODUCTION)
        assertEquals(ServerEnvironment.PRODUCTION, viewModel.uiState.value.draft.environment)
    }

    @Test
    fun `setGitLocation updates draft`() {
        viewModel.setGitLocation("/srv/app/repo.git")
        assertEquals("/srv/app/repo.git", viewModel.uiState.value.draft.gitLocation)
    }

    @Test
    fun `setLlmModel updates draft`() {
        viewModel.setLlmModel("claude-3-5-sonnet")
        assertEquals("claude-3-5-sonnet", viewModel.uiState.value.draft.llmModel)
    }

    @Test
    fun `setConnectTimeout filters non-digits`() {
        viewModel.setConnectTimeout("15s")
        assertEquals("15", viewModel.uiState.value.draft.connectTimeoutSeconds)
    }

    @Test
    fun `setKeepAlive filters non-digits`() {
        viewModel.setKeepAlive("30s")
        assertEquals("30", viewModel.uiState.value.draft.keepAliveSeconds)
    }
// --- applyPreset ---

    @Test
    fun `applyPreset phone vps sets termux defaults`() {
        viewModel.applyPreset(ServerPreset.PHONE_VPS)
        val d = viewModel.uiState.value.draft
        assertEquals("Phone VPS (Termux)", d.name)
        assertEquals("127.0.0.1", d.host)
        assertEquals("8022", d.port)
        assertEquals("/data/data/com.termux/files/usr/bin/bash", d.preferredShell)
        assertEquals(ServerEnvironment.DEVELOPMENT, d.environment)
    }

    @Test
    fun `applyPreset windows pc sets windows defaults`() {
        viewModel.applyPreset(ServerPreset.WINDOWS_PC)
        val d = viewModel.uiState.value.draft
        assertEquals("powershell.exe", d.preferredShell)
        assertEquals("D:\\Dev", d.defaultDirectory)
        assertEquals(ServerEnvironment.DEVELOPMENT, d.environment)
    }

    @Test
    fun `applyPreset mac linux pc sets Mac and Linux defaults`() {
        viewModel.applyPreset(ServerPreset.MAC_LINUX_PC)
        val d = viewModel.uiState.value.draft
        assertEquals("/bin/zsh", d.preferredShell)
        assertEquals("~/Dev", d.defaultDirectory)
        assertEquals(ServerEnvironment.DEVELOPMENT, d.environment)
    }

    @Test
    fun `applyPreset cloud vps sets production defaults`() {
        viewModel.applyPreset(ServerPreset.CLOUD_VPS)
        val d = viewModel.uiState.value.draft
        assertEquals("Cloud Linux VPS", d.name)
        assertEquals(ServerEnvironment.PRODUCTION, d.environment)
    }

    @Test
    fun `applyPreset keeps explicit non-default name`() {
        viewModel.setName("My Special Server")
        viewModel.applyPreset(ServerPreset.CLOUD_VPS)
        assertEquals("My Special Server", viewModel.uiState.value.draft.name)
    }

    // --- validation ---

    @Test
    fun `testConnection with invalid draft sets showValidation and does not call repository`() {
        viewModel.setHost("invalid host with spaces")
        viewModel.testConnection()

        coVerify(exactly = 0) { serverRepository.save(any()) }

        assertTrue(viewModel.uiState.value.showValidation)
        assertNotNull(viewModel.uiState.value.validation[ServerField.HOST])
        assertFalse(viewModel.uiState.value.isTesting)
    }

    @Test
    fun `testConnection persists the draft then reconnects`() = runTest {
        viewModel.updateDraft { validDraft }
        val server = Server(
            id = "srv-1",
            name = "Test Server",
            host = "203.0.113.10",
            port = 22,
            username = "root",
            authMethod = SshAuthMethod.PASSWORD,
            environment = ServerEnvironment.UNSPECIFIED,
        )
        coEvery { serverRepository.save(any()) } returns VmResult.Success(server)
        coEvery { connectionManager.reconnect("srv-1") } returns VmResult.Failure(
            VmError.Unexpected(summary = "stub", reason = "unit test"),
        )

        viewModel.testConnection()

        coVerify(exactly = 1) { serverRepository.save(any()) }
        coVerify(exactly = 1) { connectionManager.reconnect("srv-1") }

        assertFalse(viewModel.uiState.value.isTesting)
    }

    @Test
    fun `testConnection keeps existing server id when reconnect fails`() = runTest {
        val server = Server(
            id = "srv-existing",
            name = "Test Server",
            host = "203.0.113.10",
            port = 22,
            username = "root",
            authMethod = SshAuthMethod.PASSWORD,
        )
        coEvery { serverRepository.draftFor("srv-existing") } returns VmResult.Success(validDraft.copy(id = "srv-existing"))
        viewModel = ServerEditViewModel(
            serverRepository = serverRepository,
            connectionManager = connectionManager,
            savedStateHandle = SavedStateHandle().apply { set("serverId", "srv-existing") },
        )
        coEvery { serverRepository.save(any()) } returns VmResult.Success(server)
        coEvery { connectionManager.reconnect("srv-existing") } returns VmResult.Failure(
            VmError.Unexpected(summary = "refused", reason = "port 22"),
        )

        viewModel.testConnection()

        coVerify(exactly = 0) { serverRepository.delete(any()) }
        assertEquals("srv-existing", viewModel.uiState.value.draft.id)
    }

    @Test
    fun `testConnection save failure reports saveError`() = runTest {
        viewModel.updateDraft { validDraft }
        coEvery { serverRepository.save(any()) } returns VmResult.Failure(
            VmError.Unexpected(summary = "db down", reason = "locked"),
        )

        viewModel.testConnection()

        coVerify(exactly = 1) { serverRepository.save(any()) }
        coVerify(exactly = 0) { connectionManager.reconnect(any()) }

        assertFalse(viewModel.uiState.value.isTesting)
        assertNotNull(viewModel.uiState.value.saveError)
        assertEquals("db down", viewModel.uiState.value.saveError?.summary)
    }

    @Test
    fun `testConnection connect failure cleans up new server`() = runTest {
        viewModel.updateDraft { validDraft }
        val server = Server(
            id = "srv-new",
            name = "Test Server",
            host = "203.0.113.10",
            port = 22,
            username = "root",
            authMethod = SshAuthMethod.PASSWORD,
        )
        coEvery { serverRepository.save(any()) } returns VmResult.Success(server)
        coEvery { connectionManager.reconnect("srv-new") } returns VmResult.Failure(
            VmError.Ssh(
                summary = "connect failed",
                reason = "refused",
                host = "203.0.113.10",
                port = 22,
            ),
        )

        viewModel.testConnection()

        coVerify(exactly = 1) { serverRepository.delete("srv-new") }
        assertFalse(viewModel.uiState.value.isTesting)
        assertNotNull(viewModel.uiState.value.saveError)
        assertNull(viewModel.uiState.value.draft.id)
    }

    @Test
    fun `save with invalid draft shows validation and does not save`() {
        viewModel.setHost("not a host")
        viewModel.save()

        coVerify(exactly = 0) { serverRepository.save(any()) }
        assertTrue(viewModel.uiState.value.showValidation)
        assertFalse(viewModel.uiState.value.isSaving)
    }

    @Test
    fun `save persists then disconnects existing connection`() = runTest {
        val server = Server(
            id = "srv-1",
            name = "Test Server",
            host = "203.0.113.10",
            port = 22,
            username = "root",
            authMethod = SshAuthMethod.PASSWORD,
        )
        coEvery { serverRepository.draftFor("srv-1") } returns VmResult.Success(validDraft.copy(id = "srv-1"))
        viewModel = ServerEditViewModel(
            serverRepository = serverRepository,
            connectionManager = connectionManager,
            savedStateHandle = SavedStateHandle().apply { set("serverId", "srv-1") },
        )
        coEvery { serverRepository.save(any()) } returns VmResult.Success(server)

        viewModel.save()

        coVerify(exactly = 1) { serverRepository.save(any()) }
        coVerify(exactly = 1) { connectionManager.disconnect("srv-1") }

        assertFalse(viewModel.uiState.value.isSaving)
        assertNull(viewModel.uiState.value.saveError)
        assertEquals("srv-1", viewModel.uiState.value.savedServerId)
    }

    @Test
    fun `save failure keeps isSaving false and stores error`() = runTest {
        viewModel.updateDraft { validDraft }
        coEvery { serverRepository.save(any()) } returns VmResult.Failure(
            VmError.Unexpected(summary = "save failed", reason = "constraint"),
        )

        viewModel.save()

        coVerify(exactly = 1) { serverRepository.save(any()) }
        assertFalse(viewModel.uiState.value.isSaving)
        assertNotNull(viewModel.uiState.value.saveError)
        assertEquals("save failed", viewModel.uiState.value.saveError?.summary)
    }

    @Test
    fun `dismissError clears saveError`() = runTest {
        viewModel.updateDraft { validDraft }
        coEvery { serverRepository.save(any()) } returns VmResult.Failure(
            VmError.Unexpected(summary = "e", reason = "r"),
        )
        viewModel.save()
        assertNotNull(viewModel.uiState.value.saveError)
        viewModel.dismissError()
        assertNull(viewModel.uiState.value.saveError)
    }

    @Test
    fun `consumeSaved clears savedServerId`() {
        viewModel = ServerEditViewModel(
            serverRepository = serverRepository,
            connectionManager = connectionManager,
            savedStateHandle = SavedStateHandle(),
        )
        viewModel.consumeSaved()
        assertNull(viewModel.uiState.value.savedServerId)
    }
}
