package digital.vmstudio.code.core.network.browser

import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserAutomationTest {
    @Test
    fun `commands retain their explicit tab identity`() = runTest {
        val arguments = buildJsonObject { put("action", "read"); put("tab_id", "project-a") }
        BrowserAutomation.register { command ->
            assertEquals(arguments, command)
            BrowserAutomation.Result("project-a snapshot")
        }
        assertEquals("project-a snapshot", BrowserAutomation.execute(arguments).output)
    }

    @Test
    fun `unresponsive browser returns timeout instead of blocking the agent`() = runTest {
        BrowserAutomation.register { delay(60_000); BrowserAutomation.Result("late result") }
        val result = BrowserAutomation.execute(buildJsonObject { put("action", "read") })
        assertTrue(result.isError)
        assertTrue(result.output.contains("timed out"))
    }

    @Test
    fun `cancelling the run cancels its browser operation`() = runTest {
        val started = CompletableDeferred<Unit>()
        var stopped = false
        BrowserAutomation.register {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                stopped = true
            }
        }
        val operation = async { BrowserAutomation.execute(buildJsonObject { put("action", "read") }) }
        started.await()
        operation.cancelAndJoin()
        assertTrue(operation.isCancelled)
        assertTrue(stopped)
    }
}
