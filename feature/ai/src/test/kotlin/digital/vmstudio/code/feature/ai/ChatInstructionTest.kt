package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatInstructionTest {
    @Test
    fun planIsReadOnlyForExactlyOneTurn() {
        for (mode in AgentPermissionMode.entries) {
            for (text in listOf("/plan make edits", "/PLAN: deploy", " /plan", "/plan\nchange files")) {
                assertEquals(AgentPermissionMode.PLAN, resolveChatInstruction(text, mode).mode)
            }
            assertEquals(mode, resolveChatInstruction("continue", mode).mode)
            assertEquals(mode, resolveChatInstruction("/planet", mode).mode)
        }
    }
}
