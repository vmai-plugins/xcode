package digital.vmstudio.code.core.git

import java.io.File
import java.net.URI

/**
 * Parsed virtual GitHub workspace coordinates extracted from a `/github/owner/repo/...` path.
 */
data class GitHubWorkspacePath(
    val repoFullName: String,
    val relativePath: String,
) {
    val virtualRootPath: String get() = "/github/$repoFullName"
}

/**
 * Single source of truth for parsing virtual `/github/<owner>/<repo>/...` paths and extracting
 * `(owner, repo)` coordinates from GitHub HTTPS/SSH URLs or slugs.
 */
object GitHubPaths {
    private val GITHUB_URL_REGEX = Regex("""github\.com[:/]+([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)""")

    fun parseWorkspacePath(
        rawPath: String,
        allowShortOrSlug: Boolean = false,
    ): GitHubWorkspacePath? {
        val clean = rawPath.trim().replace('\\', '/')
        val trimmedPath = when {
            clean.startsWith("/github/") -> clean.removePrefix("/github/")
            clean.startsWith("github/") -> clean.removePrefix("github/")
            allowShortOrSlug && clean.startsWith("/gh/") -> clean.removePrefix("/gh/")
            allowShortOrSlug && clean.startsWith("gh/") -> clean.removePrefix("gh/")
            allowShortOrSlug &&
                !clean.startsWith("/") &&
                !clean.startsWith("~") &&
                !clean.contains(":") &&
                clean.contains("/") -> clean
            else -> return null
        }
        val parts = trimmedPath.split('/').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        return GitHubWorkspacePath(
            repoFullName = "${parts[0]}/${parts[1]}",
            relativePath = parts.drop(2).joinToString("/"),
        )
    }

    fun extractRepoCoordinates(repoUrl: String): Pair<String, String>? {
        val cleaned = repoUrl.trim().removeSuffix(".git").removeSuffix("/")
        if (cleaned.isBlank()) return null
        val urlMatch = GITHUB_URL_REGEX.find(cleaned)
        if (urlMatch != null) {
            val parts = urlMatch.groupValues[1].removeSuffix(".git").trim('/').split('/')
            if (parts.size >= 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                return parts[0] to parts[1]
            }
        }
        val segments = cleaned.split('/').filter { it.isNotEmpty() }
        if (segments.size < 2) return null
        val owner = segments[segments.size - 2].substringAfterLast(':')
        val repo = segments[segments.size - 1]
        if (owner.isBlank() || repo.isBlank()) return null
        return owner to repo
    }
}

/** Ensures extracted zip entry paths stay confined inside [targetDir] without Zip-Slip traversal. */
fun safeZipEntryFile(targetDir: File, entryPath: String): File? {
    if (entryPath.startsWith("/") || entryPath.contains("\\") || entryPath.contains(":")) {
        return null
    }
    val canonicalTarget = targetDir.canonicalFile
    val candidate = File(targetDir, entryPath).canonicalFile
    val targetPath = canonicalTarget.path
    val expectedPrefix = if (targetPath.endsWith(File.separator)) targetPath else targetPath + File.separator
    return if (candidate.path.startsWith(expectedPrefix) || candidate == canonicalTarget) {
        candidate
    } else {
        null
    }
}

/** Validates HTTPS archive redirects target trusted GitHub domains with no user-info or non-443 port. */
fun isTrustedGithubArchiveRedirect(uri: URI): Boolean {
    if (uri.scheme != "https") return false
    val host = uri.host?.lowercase() ?: return false
    val isGithubDomain = host == "codeload.github.com" ||
        host == "objects.githubusercontent.com" ||
        host == "raw.githubusercontent.com" ||
        host.endsWith(".github.com") ||
        host.endsWith(".githubusercontent.com")
    if (!isGithubDomain) return false
    if (uri.userInfo != null) return false
    val port = uri.port
    return port == -1 || port == 443
}
