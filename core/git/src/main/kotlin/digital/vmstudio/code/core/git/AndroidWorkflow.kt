package digital.vmstudio.code.core.git

/** Accept the normal top-level GitHub Actions trigger declarations. */
fun declaresManualDispatch(source: String): Boolean {
    val lines = source.lineSequence().map { it.substringBefore('#').trimEnd() }
        .filter { it.isNotBlank() }.toList()
    val trigger = Regex("""^(?:on|"on"|'on')\s*:\s*(.*)$""")
    val index = lines.indexOfFirst { trigger.matches(it) }
    if (index < 0) return false
    val inline = trigger.matchEntire(lines[index])!!.groupValues[1]
    if (inline.isNotBlank()) {
        val names = when {
            inline.startsWith('[') && inline.endsWith(']') -> inline.drop(1).dropLast(1).split(',')
            inline.startsWith('{') && inline.endsWith('}') -> return hasManualDispatchKey(inline)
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

private fun hasManualDispatchKey(mapping: String): Boolean {
    val key = Regex("""^\s*(?:workflow_dispatch|"workflow_dispatch"|'workflow_dispatch')\s*:""")
    var depth = 0
    var quote: Char? = null
    var escaped = false
    var entryStart = 1
    for (index in 1 until mapping.lastIndex) {
        val char = mapping[index]
        when {
            escaped -> escaped = false
            quote == '"' && char == '\\' -> escaped = true
            quote != null -> if (char == quote) quote = null
            char == '"' || char == '\'' -> quote = char
            char == '[' || char == '{' -> depth++
            char == ']' || char == '}' -> depth--
            char == ',' && depth == 0 -> {
                if (key.containsMatchIn(mapping.substring(entryStart, index))) return true
                entryStart = index + 1
            }
        }
    }
    return key.containsMatchIn(mapping.substring(entryStart, mapping.lastIndex))
}

enum class AndroidProjectKind { ROOT_GRADLE, FLUTTER, NONE }

fun androidProjectKind(paths: Collection<String>): AndroidProjectKind {
    val files = paths.toHashSet()
    fun hasGradleFile(stem: String) = "$stem.gradle" in files || "$stem.gradle.kts" in files
    // Flutter regenerates its Android wrapper. The wrapper script need not be tracked.
    if ("pubspec.yaml" in files && "lib/main.dart" in files &&
        "android/app/src/main/AndroidManifest.xml" in files && hasGradleFile("android/app/build")
    ) return AndroidProjectKind.FLUTTER
    if ("gradlew" in files && (hasGradleFile("settings") || hasGradleFile("build")) &&
        files.any { it == "src/main/AndroidManifest.xml" || it.endsWith("/src/main/AndroidManifest.xml") }
    ) return AndroidProjectKind.ROOT_GRADLE
    return AndroidProjectKind.NONE
}

fun supportsAndroidBuild(paths: Collection<String>): Boolean = androidProjectKind(paths) != AndroidProjectKind.NONE

fun canDispatchWithoutInputs(source: String): Boolean =
    declaresManualDispatch(source) &&
        !Regex("""(?i)\brequired["']?\s*:\s*["']?true\b""").containsMatchIn(source.substringBefore("\njobs:"))

fun isApkWorkflow(source: String): Boolean {
    if (!canDispatchWithoutInputs(source)) return false
    val jobs = source.lineSequence().map { it.substringBefore('#') }
        .dropWhile { !it.trimEnd().matches(Regex("""^['"]?jobs['"]?\s*:.*""")) }
        .joinToString("\n")
    val flutter = Regex("""(?i)\bflutter\s+build\s+apk\b""").containsMatchIn(jobs)
    val gradle = Regex("""(?i)\bgradlew?(?:\.bat)?\s+[^\n]*\b(?:assemble\w*|build)\b""").containsMatchIn(jobs)
    return flutter || (gradle && (jobs.contains(".apk", true) || jobs.contains("outputs/apk", true)))
}
