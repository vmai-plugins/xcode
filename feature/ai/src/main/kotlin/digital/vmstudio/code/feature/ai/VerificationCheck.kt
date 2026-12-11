package digital.vmstudio.code.feature.ai

private val workspaceAccessQuestion = Regex(
    """(?:can you (?:see|access|read)|(?:check|verify)(?: access to)?) (?:my |the |this |our )?(?:vps(?: folder| workspace)?|(?:selected |current )?(?:workspace|project folder))""",
)

internal fun isWorkspaceAccessQuestion(prompt: String): Boolean {
    val text = prompt.trim().trimEnd('?', '.', '!').lowercase()
    return text == "/verify workspace" || workspaceAccessQuestion.matches(text)
}

internal enum class CheckKind(val label: String) {
    TEST("Tests"), LINT("Lint"), BUILD("Build"), TYPE_CHECK("Type check"),
}

internal enum class CommandOutcome(val label: String) {
    PASSED("Passed"), FAILED("Failed"), RUNNING("Running"),
    SKIPPED("Skipped"), BLOCKED("Blocked"), UNKNOWN("No result recorded"),
}

/** Classifies explicit verification commands. Compound or unfamiliar commands remain in the command log. */
internal fun checkKind(command: String): CheckKind? {
    if (command.any { it in "&|;<>\n\r\u0060$" }) return null
    val words = command.trim().split(Regex("\\s+"))
    val executable = words.first().substringAfterLast('/').substringAfterLast('\\')
        .removeSuffix(".bat").removeSuffix(".cmd").removeSuffix(".exe")
    val args = words.drop(1)
    if (args.any { it in NON_VERIFICATION_FLAGS || it.startsWith("--exclude-task=") }) return null
    if (executable in setOf("gradle", "gradlew") && "-m" in args) return null
    return when (executable) {
        "gradle", "gradlew" -> args.filterNot { it.startsWith('-') }.map { argument ->
            val task = argument.substringAfterLast(':')
            when {
                task == "test" || task.matches(Regex("test[A-Z][A-Za-z0-9]*")) -> CheckKind.TEST
                task == "lint" || task.matches(Regex("lint[A-Z][A-Za-z0-9]*")) -> CheckKind.LINT
                task == "build" || task == "assemble" || task.matches(Regex("(?:assemble|bundle)[A-Z][A-Za-z0-9]*")) -> CheckKind.BUILD
                else -> null
            }
        }.distinct().singleOrNull()
        "npm", "pnpm", "yarn", "bun" -> when (args.dropWhile { it == "run" }.firstOrNull()) {
            "test" -> CheckKind.TEST
            "lint" -> CheckKind.LINT
            "build" -> CheckKind.BUILD
            "typecheck", "type-check" -> CheckKind.TYPE_CHECK
            else -> null
        }
        "pytest", "vitest", "jest" -> CheckKind.TEST
        "python", "python3" -> CheckKind.TEST.takeIf { args.take(2) == listOf("-m", "pytest") }
        "go", "cargo", "flutter", "dotnet" -> when (args.firstOrNull()) {
            "test" -> CheckKind.TEST
            "build" -> CheckKind.BUILD
            "clippy", "analyze" -> CheckKind.LINT
            else -> null
        }
        "eslint", "shellcheck", "golangci-lint" -> CheckKind.LINT
        "ruff" -> CheckKind.LINT.takeIf { args.firstOrNull() == "check" }
        "tsc" -> CheckKind.TYPE_CHECK.takeIf { "--noEmit" in args }
        else -> null
    }
}

private val NON_VERIFICATION_FLAGS = setOf("-x", "--exclude-task", "--dry-run", "--help", "-h", "--version", "--listTests", "--collect-only")

internal fun commandOutcome(tool: TranscriptItem.ToolCall, runActive: Boolean): CommandOutcome = when {
    runActive && tool.isPendingApproval -> CommandOutcome.BLOCKED
    runActive && tool.isRunning -> CommandOutcome.RUNNING
    tool.isError && (tool.output == "Rejected by user" ||
        tool.output == "The ${tool.name} tool call was not approved." ||
        tool.output == "Command not run: You did not approve it." ||
        tool.output == "Command not run\nYou did not approve it.") -> CommandOutcome.SKIPPED
    tool.isError && (tool.output == "This command is blocked" ||
        tool.output?.startsWith("This command is blocked:") == true ||
        tool.output?.startsWith("This command is blocked\n") == true) -> CommandOutcome.BLOCKED
    tool.completed && tool.isError -> CommandOutcome.FAILED
    tool.completed -> CommandOutcome.PASSED
    else -> CommandOutcome.UNKNOWN
}

internal fun latestCheckEvidence(command: String, evidence: List<TranscriptItem.ToolCall>): TranscriptItem.ToolCall? =
    evidence.lastOrNull { it.command?.trim() == command.trim() }
