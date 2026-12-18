package digital.vmstudio.code.core.connectors.google

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleAccessTest {
    private val expired = VmResult.Failure(VmError.Network(summary = "expired", statusCode = 401))

    @Test fun switchDuringRequestRejectsSuccessAndPreventsRetry() = runBlocking {
        for (response in listOf(expired, VmResult.Success("private"))) {
            var account = "first"
            var calls = 0
            val result = guardedGoogleRequest("first", { account }, { VmResult.Success(account) }) {
                calls++
                account = "second"
                response
            }
            assertTrue(result is VmResult.Failure)
            assertEquals(1, calls)
        }
    }

    @Test fun refreshesOnceOnSameAccount() = runBlocking {
        val calls = mutableListOf<String>()
        val result = guardedGoogleRequest("same", { "same" }, { VmResult.Success(if (it == null) "old" else "new") }) {
            calls += it
            if (it == "old") expired else VmResult.Success("files")
        }
        assertEquals(listOf("old", "new"), calls)
        assertEquals("files", (result as VmResult.Success).value)
    }
}
