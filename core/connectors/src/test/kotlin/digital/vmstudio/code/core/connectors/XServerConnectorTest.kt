package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.network.xserver.XServerResult
import digital.vmstudio.code.core.project.XServerClusterClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class XServerConnectorTest {
    private val client = mockk<XServerClusterClient>()
    private val preferences = MutableStateFlow(UserPreferences())
    private val repository = mockk<UserPreferencesRepository> {
        every { this@mockk.preferences } returns this@XServerConnectorTest.preferences
    }
    private val connector = XServerConnector(client, repository)

    @Test
    fun `saved pairing remains configured when node is unreachable`() = runTest {
        preferences.value = UserPreferences(xServerHost = "100.78.200.23", xServerPairingCredentialId = "credential")
        coEvery { client.storedPairingToken() } returns "test-token"
        coEvery { client.discover(any(), any()) } returns XServerResult.Failure("Connection refused")

        assertEquals(ConnectorStatus.CONFIGURED, connector.status())
        assertEquals(mapOf("host" to "100.78.200.23"), connector.currentFieldValues())
    }

    @Test
    fun `connected status requires a responding node`() = runTest {
        preferences.value = UserPreferences(xServerHost = "100.78.200.23", xServerPairingCredentialId = "credential")
        coEvery { client.storedPairingToken() } returns "test-token"
        val node = mockk<XServerClusterClient.XServerClusterNode> {
            every { isOnline } returns true
            every { name } returns "Realme"
            every { role } returns "WORKER"
        }
        coEvery { client.discover(any(), any()) } returns XServerResult.Success(listOf(node))

        assertEquals(ConnectorStatus.CONNECTED, connector.status())

        every { node.isOnline } returns false
        assertEquals(ConnectorStatus.CONFIGURED, connector.status())
    }

    @Test
    fun `unpaired connector performs no network requests`() = runTest {
        assertEquals(ConnectorStatus.NOT_CONFIGURED, connector.status())
        coVerify(exactly = 0) { client.discover(any(), any()) }
    }
}
