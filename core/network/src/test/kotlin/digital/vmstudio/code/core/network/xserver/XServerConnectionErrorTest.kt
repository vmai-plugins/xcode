package digital.vmstudio.code.core.network.xserver

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class XServerConnectionErrorTest {
    @Test fun reportsHandshakeFailureWhenListenerClosesBeforeAuthentication() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            val server = thread(isDaemon = true) {
                listener.accept().use { socket ->
                    socket.soTimeout = 5000
                    socket.getInputStream().read()
                }
            }
            val result = runBlocking {
                XServerClient().getInfo("127.0.0.1", listener.localPort, "test-token")
            }
            server.join(6000)
            assertEquals(
                XServerResult.Failure("X-Server TLS handshake failed. Open X-Server on the phone and check the runtime error."),
                result,
            )
        }
    }
}
