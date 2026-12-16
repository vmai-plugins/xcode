package digital.vmstudio.code.feature.ai

private val mention = Regex("""(?<![\w@./+-])@(?:"([^"\r\n]+)"|([\p{L}\p{N}_./-]+))(?![\w@/-])""")

internal fun chatMentions(prompt: String): Set<String> = mention.findAll(prompt)
    .map { it.groupValues[1].ifEmpty { it.groupValues[2].trimEnd('.') } }
    .filter { it.isNotBlank() && !it.equals("file", true) }
    .toSet()

internal fun matchingRepository(token: String, repositories: List<String>): String? {
    if ('/' in token) return repositories.firstOrNull { it.equals(token, true) }
        ?: token.takeIf { it.matches(Regex("""[\w-]+/[\w.-]+""")) && ".." !in it }
    return repositories.singleOrNull { it.substringAfterLast('/').equals(token, true) }
}
