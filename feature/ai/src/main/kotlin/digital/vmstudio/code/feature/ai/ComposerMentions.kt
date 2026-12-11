package digital.vmstudio.code.feature.ai

private val trailingMention = Regex("""(?:^|\s)(@[^\s@"<>]*)$""")
private val fileMention = Regex("""(?<![\w@])@file:[ \t]*(?:"([^"\r\n]+)"|([^\s"]+))""")

internal fun activeComposerMention(text: String) = trailingMention.find(text)?.groups?.get(1)

internal fun insertComposerMention(text: String, insertion: String): String {
    val active = activeComposerMention(text)
    if (active != null) return text.replaceRange(active.range, insertion)
    val separator = if (text.isEmpty() || text.last().isWhitespace()) "" else " "
    return text + separator + insertion
}

internal fun formatComposerFileMention(path: String): String =
    if (path.any(Char::isWhitespace)) "@file: \"$path\" " else "@file: $path "

internal fun composerFileMentions(prompt: String): List<String> =
    fileMention.findAll(prompt).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.distinct().toList()
