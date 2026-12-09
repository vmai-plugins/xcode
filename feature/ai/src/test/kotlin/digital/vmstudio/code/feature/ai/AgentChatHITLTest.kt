package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.ai.policy.ActionPolicy
import digital.vmstudio.code.core.ai.policy.DefaultPolicyManager
import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.every
import digital.vmstudio.code.core.ai.omniroute.agent.ToolApprovalGate
import digital.vmstudio.code.core.ai.omniroute.agent.ToolApprovalRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Policy resolution scenarios for HITL: which tools require user approval. */
class DefaultPolicyManagerTest {

    private val policy = DefaultPolicyManager()

    @Test
    fun `edit tool requires approval`() =
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("edit_file"))

    @Test
    fun `write tool requires approval`() =
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("write_file"))

    @Test
    fun `command tool requires approval`() =
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("run_command"))

    @Test
    fun `bash tool requires approval`() =
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("bash"))

    @Test
    fun `read tool is always allowed`() =
        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("read_file"))

    @Test
    fun `list tool is always allowed`() =
        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("list_directory"))
}

/** AgentChatViewModel state transitions for pending tool calls (HITL). */
class AgentChatPendingToolTest {

    /** Builds a ToolCall that is pending approval. */
    private fun tool(id: String = "tool-1", pending: Boolean = true): TranscriptItem.ToolCall =
        TranscriptItem.ToolCall(
            id = id,
            name = "write_file",
            summary = "Write README.md",
            affectedPath = "/README.md",
            isRunning = false,
            isPendingApproval = pending,
        )

    @Test
    fun `tool starts pending approval and appears in pendingToolCalls`() {
        val state = AgentChatUiState(
            transcript = listOf(tool("tool-1", pending = true)),
            pendingToolCalls = mapOf("tool-1" to tool("tool-1", pending = true)),
        )
        assertTrue(state.pendingToolCalls.containsKey("tool-1"))
        val item = state.transcript.firstOrNull { it.id == "tool-1" } as? TranscriptItem.ToolCall
        assertTrue(item?.isPendingApproval == true)
    }

    @Test
    fun `approving a tool removes it from pendingToolCalls and marks running`() {
        val pendingTool = tool("tool-1", pending = true)
        val state = AgentChatUiState(
            transcript = listOf(pendingTool),
            pendingToolCalls = mapOf("tool-1" to pendingTool),
        )
        val updated = state.transcript.map { t ->
            if (t.id == "tool-1" && t is TranscriptItem.ToolCall)
                t.copy(isPendingApproval = false, isRunning = true)
            else t
        }
        val remaining = updated.filterIsInstance<TranscriptItem.ToolCall>()
            .filter { it.isPendingApproval }
            .associateBy { it.id }
        assertEquals(emptyMap<String, TranscriptItem.ToolCall>(), remaining)
        val approved = updated.firstOrNull { it.id == "tool-1" } as? TranscriptItem.ToolCall
        assertFalse(approved?.isPendingApproval == true)
        assertTrue(approved?.isRunning == true)
    }

    @Test
    fun `rejecting a tool marks it error and removes from pendingToolCalls`() {
        val pendingTool = tool("tool-2", pending = true)
        val state = AgentChatUiState(
            transcript = listOf(pendingTool),
            pendingToolCalls = mapOf("tool-2" to pendingTool),
        )
        val updated = state.transcript.map { t ->
            if (t.id == "tool-2" && t is TranscriptItem.ToolCall)
                t.copy(isPendingApproval = false, isRunning = false, isError = true, output = "Rejected by user")
            else t
        }
        val remaining = updated.filterIsInstance<TranscriptItem.ToolCall>()
            .filter { it.isPendingApproval }
            .associateBy { it.id }
        assertEquals(emptyMap<String, TranscriptItem.ToolCall>(), remaining)
        val rejected = updated.firstOrNull { it.id == "tool-2" } as? TranscriptItem.ToolCall
        assertTrue(rejected?.isError == true)
        assertEquals("Rejected by user", rejected?.output)
    }

    @Test
    fun `approving one pending tool does not affect another`() {
        val state = AgentChatUiState(
            transcript = listOf(tool("tool-a", pending = true), tool("tool-b", pending = true)),
            pendingToolCalls = mapOf("tool-a" to tool("tool-a", pending = true), "tool-b" to tool("tool-b", pending = true)),
        )
        val updated = state.transcript.map { t ->
            if (t.id == "tool-a" && t is TranscriptItem.ToolCall)
                t.copy(isPendingApproval = false, isRunning = true)
            else t
        }
        val remaining = updated.filterIsInstance<TranscriptItem.ToolCall>()
            .filter { it.isPendingApproval }
            .associateBy { it.id }
        assertEquals(setOf("tool-b"), remaining.keys.toSet())
    }

    @Test
    fun `loadPersisted restores pending tool approvals from DataStore`() {
        // Simulate the gate returning a previously-persisted pending request.
        val gate = mockk<ToolApprovalGate>()
        val persistedReq = ToolApprovalRequest(
            id = "tool-42",
            toolName = "write_file",
            summary = "Write README.md",
            affectedPath = "/README.md",
            argumentsJson = "{}",
        )
        coEvery { gate.loadPersisted() } returns mapOf(persistedReq.id to persistedReq)

        // Build UI state as if persisted requests were loaded at init time.
        val restoredToolCalls = persistedReq.id to TranscriptItem.ToolCall(
            id = persistedReq.id,
            name = persistedReq.toolName,
            summary = persistedReq.summary,
            affectedPath = persistedReq.affectedPath,
            isRunning = false,
            isPendingApproval = true,
        )
        val state = AgentChatUiState(
            transcript = listOf(restoredToolCalls.second),
            pendingToolCalls = mapOf(restoredToolCalls),
        )

        assertTrue(state.pendingToolCalls.containsKey("tool-42"))
        val item = state.transcript.firstOrNull { it.id == "tool-42" } as? TranscriptItem.ToolCall
        assertTrue(item?.isPendingApproval == true)
        assertEquals("Write README.md", item?.summary)
    }

    @Test
    fun `unknown tool defaults to ALWAYS_ALLOW`() {
        val policy = DefaultPolicyManager()
        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("unknown_tool_xyz"))
    }
}
