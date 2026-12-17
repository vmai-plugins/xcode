package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import kotlinx.coroutines.withTimeoutOrNull

private val accessQuestion = Regex(
    """(?:can you (?:see|access|read|find|detect|list)|(?:check|verify)(?: access to)?) (?:(?:my|the|this|our) )?(?:vps(?: folder| directory| workspace)?|(?:selected |current )?(?:workspace|project folder))""",
)
private val backendQuestion = Regex(
    """(?:can you|could you|do you) (?:see|access|find|detect|locate) (?:(?:it['’]?s|the|our|my|this|its|the site['’]s|the app['’]s) )?backend(?: files| folder| directory)? (?:on|in) (?:(?:our|my|the|this|selected|current) )?(?:vps|server)(?: folder| directory)?""",
)

internal fun isWorkspaceAccessQuestion(prompt: String): Boolean {
    val text = prompt.trim().trimEnd('?', '.', '!').trimEnd().lowercase()
    return text == "/verify workspace" || accessQuestion.matches(text) || backendQuestion.matches(text)
}

internal fun canVerifySftpWorkspace(server: String?, directory: String): Boolean =
    !RemoteFileSystem.isLocalServer(server) && directory.isNotBlank() &&
        !directory.startsWith("/github/", ignoreCase = true) &&
        !directory.startsWith("/vmhub/", ignoreCase = true) &&
        !directory.startsWith("content://", ignoreCase = true)

internal suspend fun verifySftpWorkspace(
    fileSystem: RemoteFileSystem,
    server: String,
    directory: String,
    target: String,
): Pair<Boolean, String> {
    if (!canVerifySftpWorkspace(server, directory)) {
        return false to "Select a VPS and project folder in this chat, then use Verify VPS folder."
    }

    return when (val result = withTimeoutOrNull(15_000L) { fileSystem.list(server, directory) }) {
        is VmResult.Failure -> false to "Could not list $directory on $target. ${result.error.summary}"
        null -> false to "The SFTP check for $directory on $target timed out."
        is VmResult.Success -> {
            val visible = result.value.filterNot { it.isHidden }
            val markers = visible.map { it.name.lowercase() }.toSet()
            val recognized = listOf("wp-admin", "wp-includes", "composer.json", "artisan", "package.json", "manage.py", "backend", "server")
                .filter { it in markers }
            val evidence = if (recognized.isEmpty()) {
                "No recognized backend markers are visible at this level."
            } else {
                "Visible project markers: ${recognized.joinToString()}."
            }
            true to "Verified SFTP access to $directory on $target. The folder contains ${visible.size} visible entries. $evidence This check lists the folder only."
        }
    }
}
