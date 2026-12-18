package digital.vmstudio.code.core.ai.omniroute.agent

import digital.vmstudio.code.core.common.error.VmError
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRejectionTest {
    @Test fun transientFailuresDoNotDisableStreaming() {
        assertFalse(VmError.Offline().isStreamRejection())
        for (code in listOf(null, 408, 429, 500, 502, 503, 504)) {
            assertFalse(VmError.Network("Connection failed", statusCode = code).isStreamRejection())
        }
        assertTrue(VmError.Network("Not acceptable", statusCode = 406).isStreamRejection())
    }
}
