package digital.vmstudio.code.core.ai.omniroute.agent

import android.content.Context
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolApprovalGateTest {

    private val gate = DefaultToolApprovalGate(mockk<Context>(relaxed = true))

    @Test
    fun `request suspends until resolved approved`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-1", toolName = "write_file", summary = "Write README.md", affectedPath = "/README.md", argumentsJson = "{}")
        val decision = async { gate.request(request) }
        gate.pending.first { it.containsKey(request.id) }
        assertEquals(mapOf(request.id to request), gate.pending.value)
        gate.resolve(request.id, true)
        assertTrue(decision.await())
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun `request suspends until resolved rejected`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-2", toolName = "run_command", summary = "rm -rf build", affectedPath = null, argumentsJson = "{}")
        val decision = async { gate.request(request) }
        gate.pending.first { it.containsKey(request.id) }
        assertEquals(mapOf(request.id to request), gate.pending.value)
        gate.resolve(request.id, false)
        assertFalse(decision.await())
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun `resolving a stale id does not decide the outstanding request`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-3", toolName = "edit_file", summary = "Edit file", affectedPath = "/a", argumentsJson = "{}")
        val decision = async { gate.request(request) }
        gate.pending.first { it.containsKey(request.id) }
        gate.resolve("wrong-id", true)
        assertFalse(decision.isCompleted)
        gate.resolve(request.id, true)
        assertTrue(decision.await())
    }

    @Test
    fun `denyPending completes with false`() = runBlocking {
        val request = ToolApprovalRequest(id = "req-4", toolName = "bash", summary = "ls", affectedPath = null, argumentsJson = "{}")
        val decision = async { gate.request(request) }
        gate.pending.first { it.containsKey(request.id) }
        gate.denyAllPending()
        assertFalse(decision.await())
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun `second request replaces the pending one`() = runBlocking {
        val first = ToolApprovalRequest(id = "req-5", toolName = "write_file", summary = "First", affectedPath = "/a", argumentsJson = "{}")
        val firstDecision = async { gate.request(first) }
        gate.pending.first { it.containsKey(first.id) }
        val second = ToolApprovalRequest(id = "req-6", toolName = "edit_file", summary = "Second", affectedPath = "/b", argumentsJson = "{}")
        gate.resolve(first.id, true) // resolves first immediately
        assertTrue(firstDecision.await())
        val secondDecision = async { gate.request(second) }
        gate.pending.first { it.containsKey(second.id) }
        gate.resolve(second.id, true)
        assertTrue(secondDecision.await())
    }
}
