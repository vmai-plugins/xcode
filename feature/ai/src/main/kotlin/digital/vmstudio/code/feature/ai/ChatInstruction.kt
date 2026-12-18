package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.ai.model.AgentPermissionMode

internal data class ChatInstruction(val prompt: String, val mode: AgentPermissionMode)

private val planCommand = Regex("""^/plan(?=[:\s]|$)""", RegexOption.IGNORE_CASE)

internal fun resolveChatInstruction(text: String, mode: AgentPermissionMode): ChatInstruction {
    val input = text.trim()
    val command = planCommand.find(input) ?: return ChatInstruction(text, mode)
    val task = input.substring(command.value.length).trimStart(':', ' ')
    return ChatInstruction(
        "Prepare a read-only implementation plan for $task\n" +
            "Include affected files, risks and verification steps. Wait for approval before making changes.",
        AgentPermissionMode.PLAN,
    )
}
