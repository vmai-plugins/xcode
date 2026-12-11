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
