package digital.vmstudio.code.core.ai.computeruse

import kotlinx.coroutines.runBlocking
import digital.vmstudio.code.core.common.result.VmResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerHealthTest {
    private val valid = """{
        "nodeId":"phone", "role":"worker", "deviceName":"Android", "androidVersion":"15",
        "apiLevel":35, "uptimeMillis":123, "batteryPercent":-1, "batteryCharging":false,
        "batteryTemperatureC":31.5, "totalStorageBytes":8000000000, "availableStorageBytes":2,
        "totalMemoryBytes":4, "availableMemoryBytes":1, "lanAddresses":[], "extra":true
    }"""

    @Test fun validatesIdentityAndWireTypes() {
        assertEquals(XServerHealth("phone", "worker", -1, false), parseWorkerHealth(valid, "phone"))
        assertNull(parseWorkerHealth(valid, "other"))
        for (body in listOf("", "{}", "[]", "<html>", valid.dropLast(1), valid.replace("-1", "101"),
            valid.replace("false", "\"false\""), valid.replace("worker", " "), valid.replace("-1", "\"80\""))) {
            assertNull(parseWorkerHealth(body, "phone"))
        }
    }

    @Test fun invalidEndpointsReturnFailures() = runBlocking {
        val client = XServerComputerUseClient()
        for ((host, port) in listOf("" to 19091, "a/b" to 19091, "host" to 0, "host" to 65536)) {
            assertTrue(client.health("phone", host, port, "token") is VmResult.Failure)
            assertTrue(client.runtimeStop(host, port, "token") is VmResult.Failure)
        }
        assertEquals("::1", workerUrl("::1", 19091, "/health").host)
    }
}
