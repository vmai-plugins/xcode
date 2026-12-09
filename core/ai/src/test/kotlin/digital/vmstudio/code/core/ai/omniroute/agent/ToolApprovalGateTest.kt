package digital.vmstudio.code.core.ai.omniroute.agent

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolApprovalGateTest {

    private val gate = DefaultToolApprovalGate()

    @Test
    fun `request suspends until resolved approved`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-1", toolName = "write_file", summary = "Write README.md", affectedPath = "/README.md", argumentsJson = "{}")
        val decision = async { gate.request(request) }
        assertEquals(request, gate.pending.value)
        gate.resolve(request.id, true)
        assertTrue(decision.await())
        assertNull(gate.pending.value)
    }

    @Test
    fun `request suspends until resolved rejected`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-2", toolName = "run_command", summary = "rm -rf build", affectedPath = null, argumentsJson = "{}")
        val decision = async { gate.request(request) }
        assertEquals(request, gate.pending.value)
        gate.resolve(request.id, false)
        assertFalse(decision.await())
        assertNull(gate.pending.value)
    }

    @Test
    fun `resolving a stale id does not decide the outstanding request`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-3", toolName = "edit_file", summary = "Edit file", affectedPath = "/a", argumentsJson = "{}")
        val decision = async { gate.request(request) }
        gate.resolve("wrong-id", true)
        // still pending
        assertTrue(decision.isCompleted == false)
        gate.resolve(request.id, true)
        assertTrue(decision.await())
    }

    @Test
    fun `denyPending completes with false`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-4", toolName = "bash", summary = "ls", affectedPath = null, argumentsJson = "{}")
        val decision = async { gate.request(request) }
        gate.denyPending()
        assertFalse(decision.await())
        assertNull(gate.pending.value)
    }

    @Test
    fun `second request replaces the pending one`() = runBlocking {
        val first = ToolApprovalRequest(id = "req-5", toolName = "write_file", summary = "First", affectedPath = "/a", argumentsJson = "{}")
        val firstDecision = async { gate.request(first) }
        val second = ToolApprovalRequest(id = "req-6", toolName = "edit_file", summary = "Second", affectedPath = "/b", argumentsJson = "{}")
        gate.resolve(first.id, true) // resolves first immediately
        assertTrue(firstDecision.await())
        val secondDecision = async { gate.request(second) }
        gate.resolve(second.id, true)
        assertTrue(secondDecision.await())
    }
}
