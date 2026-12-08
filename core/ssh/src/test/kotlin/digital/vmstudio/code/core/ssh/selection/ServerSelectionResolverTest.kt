package digital.vmstudio.code.core.ssh.selection

import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.database.entity.SshAuthMethod
import digital.vmstudio.code.core.ssh.model.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerSelectionResolverTest {

    private val resolver = ServerSelectionResolver()

    private fun server(
        id: String,
        host: String,
        environment: ServerEnvironment = ServerEnvironment.UNSPECIFIED,
        lastConnectedAtMillis: Long = 0L,
    ) = Server(
        id = id,
        name = id,
        host = host,
        port = 22,
        username = "user",
        authMethod = SshAuthMethod.PASSWORD,
        environment = environment,
        lastConnectedAtMillis = lastConnectedAtMillis,
    )

    @Test
    fun `explicit remote server wins`() {
        val selected = resolver.select(
            servers = listOf(server("prod", "prod.example.com"), server("other", "other.example.com")),
            requestedServerId = "other",
        )

        assertEquals("other", selected.server?.id)
        assertEquals(ServerSelectionReason.REQUESTED, selected.reason)
    }

    @Test
    fun `linux path redirects local request to preferred remote`() {
        val selected = resolver.select(
            servers = listOf(
                server("laptop", "192.168.1.20"),
                server("prod", "prod.example.com", ServerEnvironment.PRODUCTION),
            ),
            requestedServerId = "laptop",
            path = "/home/user/project",
        )

        assertEquals("prod", selected.server?.id)
        assertEquals(ServerSelectionReason.PREFERRED_REMOTE, selected.reason)
    }

    @Test
    fun `valid auto connect server is used`() {
        val selected = resolver.select(
            servers = listOf(server("saved", "saved.example.com"), server("other", "other.example.com")),
            autoConnectServerId = "saved",
        )

        assertEquals("saved", selected.server?.id)
        assertEquals(ServerSelectionReason.AUTO_CONNECT, selected.reason)
    }

    @Test
    fun `empty server list returns no selection`() {
        val selected = resolver.select(emptyList())

        assertNull(selected.server)
        assertEquals(ServerSelectionReason.NONE, selected.reason)
    }
}
