package digital.vmstudio.code.feature.settings

/** Accept the normal top-level GitHub Actions trigger declarations. */
internal fun declaresManualDispatch(source: String): Boolean {
    val lines = source.lineSequence().map { it.substringBefore('#').trimEnd() }
        .filter { it.isNotBlank() }.toList()
    val trigger = Regex("""^(?:on|"on"|'on')\s*:\s*(.*)$""")
    val index = lines.indexOfFirst { trigger.matches(it) }
    if (index < 0) return false
    val inline = trigger.matchEntire(lines[index])!!.groupValues[1]
    if (inline.isNotBlank()) {
        val names = when {
            inline.startsWith('[') && inline.endsWith(']') -> inline.drop(1).dropLast(1).split(',')
            inline.startsWith('{') && inline.endsWith('}') ->
                return Regex("""^\{\s*['"]?workflow_dispatch['"]?\s*:""").containsMatchIn(inline)
            else -> listOf(inline)
        }
        return names.any { it.trim().trim('"', '\'') == "workflow_dispatch" }
    }
    val block = lines.drop(index + 1).takeWhile { it.first().isWhitespace() || it.startsWith("- ") }
    val indent = block.minOfOrNull { it.indexOfFirst { char -> !char.isWhitespace() } } ?: return false
    return block.any {
        it.indexOfFirst { char -> !char.isWhitespace() } == indent &&
            Regex("""^(?:-\s*)?['"]?workflow_dispatch['"]?\s*(?::.*)?$""").matches(it.trim())
    }
}
