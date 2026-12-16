package digital.vmstudio.xserver

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerPairingPayloadTest {

    @Test
    fun `pairing payload rules require canonical protocol`() {
        assertEquals("xserver-v1", XServerPairingPayloadProtocol.PROTOCOL)
        assertEquals("pairing", XServerPairingPayloadProtocol.KIND)
    }

    @Test
    fun `host candidates are de duplicated and limited`() {
        val hosts = XServerPairingPayloadProtocol.normalizeHosts(
            listOf("192.168.1.20", "", "192.168.1.20", " 10.0.0.5 ", "x") +
                (1..12).map { "192.168.1.$it" },
        )
        assertTrue(hosts.size <= 8)
        assertEquals("192.168.1.20", hosts.first())
        assertEquals(1, hosts.count { it == "192.168.1.20" })
    }
}
