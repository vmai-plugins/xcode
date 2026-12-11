package digital.vmstudio.code.feature.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class TaskReviewEvidenceTest {
    @Test
    fun `only isolated access questions use the read-only workspace probe`() {
        assertTrue(isWorkspaceAccessQuestion("Can you see my VPS folder?"))
        assertTrue(isWorkspaceAccessQuestion("Verify access to the selected workspace."))
        assertTrue(isWorkspaceAccessQuestion("/verify workspace"))
        assertFalse(isWorkspaceAccessQuestion("Can you see my VPS folder and build the APK?"))
        assertFalse(isWorkspaceAccessQuestion("Check my VPS for failing jobs"))
    }

    @Test
    fun `checklist uses the latest exact command evidence`() {
        val first = TranscriptItem.ToolCall("first", "run_command", "Tests", null, false, command = "npm test", completed = true)
        val retry = first.copy(id = "retry", isError = true)
        val other = first.copy(id = "other", command = "npm test -- --watch")
        val evidence = listOf(first, retry, other)
        assertEquals(retry, latestCheckEvidence("npm test", evidence))
        assertNull(latestCheckEvidence("npm run lint", evidence))
    }

    @Test
    fun `a finished command records its result and clears pending approval`() {
        val command = TranscriptItem.ToolCall(
            id = "tool-test",
            name = "run_command",
            summary = "Run tests",
            affectedPath = null,
            isRunning = false,
            isPendingApproval = true,
            command = "./gradlew testDebugUnitTest",
        )
        val recorded = listOf(command).finishToolCall(command.id, isError = true, output = "Test failed")
            .single() as TranscriptItem.ToolCall

        assertFalse(command.completed)
        assertTrue(recorded.completed)
        assertTrue(recorded.isError)
        assertFalse(recorded.isPendingApproval)
        assertEquals(command.command, recorded.command)
        assertEquals("Test failed", recorded.output)
    }

    @Test
    fun `recognizes common checks and leaves ambiguous commands in the log`() {
        assertEquals(CheckKind.TEST, checkKind(".\\gradlew.bat :app:testDebugUnitTest --offline"))
        assertEquals(CheckKind.LINT, checkKind("pnpm run lint"))
        assertEquals(CheckKind.BUILD, checkKind("cargo build"))
        assertEquals(CheckKind.TYPE_CHECK, checkKind("tsc --noEmit"))
        assertNull(checkKind("npm test || true"))
        assertNull(checkKind("./gradlew test lint"))
        assertNull(checkKind("./gradlew test -x test"))
        assertNull(checkKind("pytest --collect-only"))
    }

    @Test
    fun `approval and missing evidence do not count as a pass`() {
        val pending = TranscriptItem.ToolCall("tool-test", "run_command", "Tests", null, false, isPendingApproval = true)
        assertEquals(CommandOutcome.BLOCKED, commandOutcome(pending, runActive = true))
        assertEquals(CommandOutcome.UNKNOWN, commandOutcome(pending, runActive = false))
        val rejected = pending.copy(isPendingApproval = false, isError = true, output = "The run_command tool call was not approved.", completed = true)
        assertEquals(CommandOutcome.SKIPPED, commandOutcome(rejected, runActive = false))
        assertEquals(CommandOutcome.SKIPPED, commandOutcome(
            rejected.copy(output = "Command not run: You did not approve it."), runActive = false,
        ))
        assertEquals(CommandOutcome.BLOCKED, commandOutcome(
            rejected.copy(output = "This command is blocked: policy rule"), runActive = false,
        ))
        assertEquals(CommandOutcome.PASSED, commandOutcome(rejected.copy(isError = false), runActive = false))
    }
}
