package digital.vmstudio.code.feature.settings

enum class RepositoryBuildKind(val label: String) {
    ANDROID_APP("Android app"),
    ANDROID_LIBRARY("Android library"),
    WORDPRESS_PLUGIN("WordPress plugin"),
    GRADLE("Gradle project"),
    OTHER("Other repository"),
    UNKNOWN("Could not inspect repository"),
}

private val applicationPlugin = Regex("""["'](?:com\.android\.application|vmstudio\.android\.application)["']|alias\s*\(\s*libs\.plugins\.android\.application\s*\)""")
private val androidLibrary = Regex("""["'](?:com\.android\.library|vmstudio\.android\.library)["']|alias\s*\(\s*libs\.plugins\.android\.library\s*\)""")
private val pluginHeader = Regex("""(?im)^\s*(?:/\*+|\*|//|#)?\s*Plugin Name:\s*\S""")

internal fun repositoryBuildKind(
    paths: Set<String>,
    gradleScripts: List<String>,
    phpHeaders: List<String>,
): RepositoryBuildKind = when {
    gradleScripts.any { script -> declaresPlugin(script, applicationPlugin) } -> RepositoryBuildKind.ANDROID_APP
    gradleScripts.any { script -> declaresPlugin(script, androidLibrary) } -> RepositoryBuildKind.ANDROID_LIBRARY
    phpHeaders.any(pluginHeader::containsMatchIn) -> RepositoryBuildKind.WORDPRESS_PLUGIN
    paths.any { it.substringAfterLast('/') in setOf("build.gradle", "build.gradle.kts") } -> RepositoryBuildKind.GRADLE
    else -> RepositoryBuildKind.OTHER
}

private fun declaresPlugin(script: String, plugin: Regex): Boolean =
    script.lineSequence().any { line ->
        !line.trimStart().startsWith("//") && !Regex("""\bapply\s+false\b""").containsMatchIn(line) &&
            plugin.containsMatchIn(line)
    }

internal fun supportsManualApkBuild(workflow: String): Boolean {
    val eventLine = Regex("""(?m)^(?:on|["']on["'])\s*:(.*)$""").find(workflow) ?: return false
    val inline = eventLine.groupValues[1].substringBefore('#')
    val block = workflow.substring(eventLine.range.last + 1).lineSequence()
        .drop(1).takeWhile { it.isBlank() || it.startsWith(' ') || it.trimStart().startsWith('#') }
    val hasDispatch = Regex("""(?:^|[\s,{\[]|["'])workflow_dispatch(?:$|[\s,}:\]]|["'])""").containsMatchIn(inline) ||
        block.any { Regex("""^\s+(?:-\s+)?["']?workflow_dispatch["']?\s*:?(?:\s+#.*)?\s*$""").matches(it) }
    val assemblesApk = Regex("""\bassemble(?:Debug|Release|\b)""", RegexOption.IGNORE_CASE)
        .containsMatchIn(workflow.lineSequence().filterNot { it.trimStart().startsWith('#') }.joinToString("\n"))
    return hasDispatch && assemblesApk
}

data class ApkBuildVariantInput(val key: String, val choices: List<String>, val defaultValue: String?)

internal fun apkBuildVariantInput(workflow: String): ApkBuildVariantInput? {
    val lines = workflow.lineSequence().filter { it.isNotBlank() && !it.trimStart().startsWith('#') }.toList()
    fun indent(line: String) = line.indexOfFirst { !it.isWhitespace() }
    fun children(index: Int) = lines.drop(index + 1).takeWhile { indent(it) > indent(lines[index]) }
    val on = lines.indexOfFirst { it.trimEnd() in setOf("on:", "'on':", "\"on\":") }
    if (on < 0) return null
    val dispatchLine = children(on).firstOrNull { it.trim() == "workflow_dispatch:" } ?: return null
    val inputsLine = children(lines.indexOf(dispatchLine)).firstOrNull { it.trim() == "inputs:" } ?: return null
    val variant = children(lines.indexOf(inputsLine)).firstOrNull {
        it.trim() in setOf("variant:", "build_variant:", "build_type:")
    } ?: return null
    val properties = children(lines.indexOf(variant))
    if (properties.none { it.trim() == "type: choice" }) return null
    val options = properties.indexOfFirst { it.trim() == "options:" }
    if (options < 0) return null
    fun value(line: String) = line.trim().substringBefore(" #").trim().trim('\'', '"')
    val choices = properties.drop(options + 1)
        .takeWhile { it.trimStart().startsWith("- ") }
        .map { value(it.trimStart().removePrefix("- ")) }
        .filter { it.matches(Regex("[a-zA-Z0-9._-]+")) }.distinct()
    if (choices.isEmpty()) return null
    val default = properties.firstOrNull { it.trimStart().startsWith("default:") }
        ?.substringAfter(':')?.let(::value)?.takeIf { it in choices }
    return ApkBuildVariantInput(variant.trim().removeSuffix(":"), choices, default)
}