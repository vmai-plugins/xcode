package digital.vmstudio.code.feature.projects

import android.content.Context
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitHubWorkflow
import digital.vmstudio.code.core.git.isApkWorkflow
import java.io.File
import java.time.Instant
import digital.vmstudio.code.core.git.APK_ARCHIVE_LIMIT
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

private const val MAX_BYTES = APK_ARCHIVE_LIMIT

internal fun extractApks(zip: File, cache: File, accepts: (File) -> Boolean): List<Pair<String, File>> =
    digital.vmstudio.code.core.git.extractApks(zip, cache, accepts)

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
