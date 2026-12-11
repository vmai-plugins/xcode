package digital.vmstudio.code.core.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerClusterNodeTest {

    @Test
    fun `direct node fields map to cluster identity`() {
        val node = XServerClusterClient.XServerClusterNode(
            nodeId = "node-1",
            name = "Test Phone",
            role = "WORKER",
            protocol = "xserver-v1",
            host = "192.168.1.50",
            port = 19091,
            tlsFingerprint = "SHA256:test",
            deviceKeySha256 = "device-test",
            batteryPercent = 72,
            batteryCharging = true,
            availableStorageBytes = 5_000_000_000,
            availableMemoryBytes = 1_000_000_000,
            latenciesMillis = 18,
            isOnline = true,
        )

        assertEquals("node-1", node.nodeId)
        assertEquals("WORKER", node.role)
        assertEquals(19091, node.port)
        assertEquals("xserver-v1", node.protocol)
        assertEquals(72, node.batteryPercent)
        assertTrue(node.isOnline)
        assertTrue(node.batteryCharging)
    }
}
