package digital.vmstudio.code.feature.projects

import android.content.Context
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitHubWorkflow
import digital.vmstudio.code.core.git.isApkWorkflow
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CloudBuild(val repo: String, val branch: String, val workflowId: Long, val runId: Long)

internal suspend fun GitHubRepositoryClient.apkWorkflow(repo: String, branch: String): GitHubWorkflow {
    val workflows = when (val result = listWorkflows(repo)) {
        is VmResult.Success -> result.value
        is VmResult.Failure -> error(result.error.summary)
    }
    val matches = workflows.filter { it.state == "active" }.filter { workflow ->
        val source = getFileContent(repo, workflow.path, branch)
        source is VmResult.Success && isApkWorkflow(source.value)
    }
    check(matches.isNotEmpty()) { "No manual APK workflow without required inputs on $branch. Check GitHub Actions." }
    return matches.singleOrNull() ?: error("Several APK workflows match. Select one in GitHub Projects.")
}

private const val MAX_BYTES = 300L * 1024 * 1024

/** Ignore all path components supplied by the archive and bound the expanded output. */
internal fun extractApks(zip: File, cache: File, accepts: (File) -> Boolean): List<Pair<String, File>> {
    val result = mutableListOf<Pair<String, File>>()
    var remaining = MAX_BYTES
    try {
        ZipFile(zip).use { input ->
            require(input.size() <= 5000) { "Too many files in build archive" }
            for (entry in input.entries().asSequence()) {
                if (entry.isDirectory || !entry.name.endsWith(".apk", true)) continue
                val name = safeApkDisplayName(entry.name.substringAfterLast('/'))
                require(entry.size in 1..remaining && result.size < 12) { "APK archive exceeds phone limits" }
                val target = File.createTempFile("build-", ".apk", cache)
                var keep = false
                try {
                    input.getInputStream(entry).use { stream ->
                        target.outputStream().buffered().use { out ->
                            val buffer = ByteArray(32768)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                remaining -= count
                                require(remaining >= 0) { "APK archive exceeds phone limits" }
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                    if (target.length() == entry.size && accepts(target)) {
                        result.add(name to target)
                        keep = true
                    }
                } finally {
                    if (!keep) target.delete()
                }
            }
        }
        return result
    } catch (error: Exception) {
        result.forEach { it.second.delete() }
        throw error
    }
}

@Suppress("DEPRECATION")
internal suspend fun GitHubRepositoryClient.fetchApks(context: Context, build: CloudBuild): List<ApkArtifact> =
    withContext(Dispatchers.IO) {
        val artifacts = when (val result = listWorkflowArtifacts(build.repo, build.runId)) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> error(result.error.summary)
        }
        val cache = File(context.cacheDir, "github-apks").apply { mkdirs() }
        val candidates = artifacts.filter { !it.isExpired && it.sizeInBytes in 1..MAX_BYTES &&
            !Regex("(?i)(report|log|mapping|symbols|coverage|lint)").containsMatchIn(it.name) }
        require(candidates.size <= 12 && candidates.sumOf { it.sizeInBytes } <= MAX_BYTES) {
            "Build archives exceed 300 MB. Choose a smaller build in GitHub Actions."
        }
        candidates.flatMap { artifact ->
            val zip = File.createTempFile("run-", ".zip", cache)
            try {
                when (val response = downloadArtifact(build.repo, artifact.id, zip)) {
                    is VmResult.Failure -> error(response.error.summary)
                    is VmResult.Success -> Unit
                }
                extractApks(zip, cache) { file ->
                    context.packageManager.getPackageArchiveInfo(file.absolutePath, 0) != null
                }.map { (name, file) ->
                    ApkArtifact(name, file.absolutePath, file.length(), Instant.parse(artifact.createdAt).epochSecond,
                        isRemote = false, fromGitHub = true)
                }
            } finally {
                zip.delete()
            }
        }
    }
