package digital.vmstudio.code.core.git

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.common.result.map
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.io.File
import digital.vmstudio.code.core.common.result.VmErrorException
import digital.vmstudio.code.core.common.result.getOrThrow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

data class GitHubRepository(
    val id: Long,
    val fullName: String,
    val description: String?,
    val cloneUrl: String,
    val defaultBranch: String,
    val isPrivate: Boolean,
)

data class GitHubTreeItem(
    val path: String,
    val type: String,
    val size: Long = 0,
)

data class GitHubArtifact(
    val id: Long,
    val name: String,
    val sizeInBytes: Long,
    val archiveDownloadUrl: String,
    val createdAt: String,
    val isExpired: Boolean = false,
    val digest: String? = null,
)

data class GitHubDeviceAuth(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int,
) {
    /** Pre-fills the one-time code on GitHub's verification page so 1 click leads straight to Authorize. */
    val verificationUrlWithCode: String
        get() {
            val sep = if ('?' in verificationUri) '&' else '?'
            return "$verificationUri${sep}user_code=${URLEncoder.encode(userCode, StandardCharsets.UTF_8.name())}"
        }
}

sealed interface GitHubDevicePollResult {
    data class Success(val accessToken: String) : GitHubDevicePollResult
    data object Pending : GitHubDevicePollResult
    data class SlowDown(val intervalSeconds: Int? = null) : GitHubDevicePollResult
    data class Error(val message: String) : GitHubDevicePollResult
}

data class GitHubWorkflow(
    val id: Long,
    val name: String,
    val path: String,
    val state: String,
    val badgeUrl: String? = null,
)

data class GitHubWorkflowRun(
    val id: Long,
    val name: String,
    val displayTitle: String,
    val headBranch: String,
    val status: String,
    val conclusion: String?,
    val runNumber: Int,
    val event: String,
    val htmlUrl: String,
    val createdAt: String,
    val updatedAt: String,
    val workflowId: Long? = null,
)

data class GitHubWorkflowJob(
    val id: Long,
    val runId: Long,
    val name: String,
    val status: String,
    val conclusion: String?,
    val steps: List<GitHubWorkflowStep> = emptyList(),
)

data class GitHubWorkflowStep(
    val name: String,
    val status: String,
    val conclusion: String?,
    val number: Int,
)


fun GitHubRepository.codespacesUrl(): String {
    require(fullName.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
        "GitHub returned an invalid repository name."
    }
    val encodedName = URLEncoder.encode(fullName, StandardCharsets.UTF_8.name())
    return "https://github.com/codespaces/new?repo=$encodedName"
}

@Singleton
class GitHubRepositoryClient @Inject constructor(
    private val httpClient: VmHttpClient,
    private val preferences: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
) {
    private val repositoryCacheMutex = Mutex()
    private var cachedCredentialId: String? = null
    private var cachedRepositories: List<GitHubRepository>? = null
    private val phoneWorkspaceLock = Mutex()


    suspend fun saveToken(token: String): VmResult<Unit> {
        val cleaned = token.trim()
        if (cleaned.isBlank()) {
            return VmResult.Failure(VmError.Validation(summary = "GitHub token cannot be empty"))
        }

        val previousId = preferences.preferences.first().githubTokenCredentialId
        val secret = Secret.of(cleaned)
        val stored = try {
            credentialStore.put(
                type = SecretType.GIT_HTTP_TOKEN,
                label = "GitHub Token",
                secret = secret,
            )
        } finally {
            secret.wipe()
        }
        val credentialId = when (stored) {
            is VmResult.Failure -> return stored
            is VmResult.Success -> stored.value.id
        }
        val username = fetchAuthenticatedUsername(cleaned)
        preferences.setGithubConnection(credentialId, username)
        repositoryCacheMutex.lock()
        try {
            cachedCredentialId = null
            cachedRepositories = null
        } finally {
            repositoryCacheMutex.unlock()
        }
        previousId?.takeIf { it != credentialId }?.let { oldId ->
            if (credentialStore.reference(oldId) is VmResult.Success) {
                runCatching { credentialStore.delete(oldId) }
            }
        }
        return VmResult.Success(Unit)
    }

    suspend fun refreshUsername(bypassOfflineCheck: Boolean = false): VmResult<String?> {
        val currentPrefs = preferences.preferences.first()
        val credId = currentPrefs.githubTokenCredentialId ?: return VmResult.Success(null)
        val secret = when (val res = readToken()) {
            is VmResult.Failure -> return res
            is VmResult.Success -> res.value
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val username = fetchAuthenticatedUsername(token, bypassOfflineCheck) ?: currentPrefs.githubUsername
            if (username != null && username != currentPrefs.githubUsername) {
                preferences.setGithubConnection(credId, username)
            }
            VmResult.Success(username)
        } finally {
            secret.wipe()
        }
    }

    private suspend fun fetchAuthenticatedUsername(token: String, bypassOfflineCheck: Boolean = false): String? {
        if (token.isBlank()) return null
        val request = Request.Builder()
            .url(USER_URL)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        return when (val response = httpClient.execute(request, RetryPolicy.NONE, bypassOfflineCheck)) {
            is VmResult.Success -> runCatching {
                org.json.JSONObject(response.value).optString("login").takeIf { it.isNotBlank() }
            }.getOrNull()
            is VmResult.Failure -> null
        }
    }

    suspend fun hasToken(): Boolean {
        val credentialId = preferences.preferences.first().githubTokenCredentialId ?: return false
        return credentialStore.reference(credentialId) is VmResult.Success
    }

    suspend fun clearToken(): VmResult<Unit> {
        val currentId = preferences.preferences.first().githubTokenCredentialId
        preferences.setGithubConnection(null, null)
        repositoryCacheMutex.lock()
        try {
            cachedCredentialId = null
            cachedRepositories = null
        } finally {
            repositoryCacheMutex.unlock()
        }
        currentId?.let { id ->
            if (credentialStore.reference(id) is VmResult.Success) {
                credentialStore.delete(id)
            }
        }
        return VmResult.Success(Unit)
    }

    suspend fun repositories(
        forceRefresh: Boolean = false,
        onIncomplete: () -> Unit = {},
    ): VmResult<List<GitHubRepository>> {
        repositoryCacheMutex.lock()
        try {
            val credentialId = preferences.preferences.first().githubTokenCredentialId
            if (!forceRefresh && credentialId != null && credentialId == cachedCredentialId) {
                cachedRepositories?.let { return VmResult.Success(it) }
            }

            var incomplete = false
            return when (val result = fetchRepositories { incomplete = true }) {
                is VmResult.Failure -> result
                is VmResult.Success -> {
                    if (incomplete) {
                        onIncomplete()
                    } else {
                        cachedCredentialId = credentialId
                        cachedRepositories = result.value
                    }
                    result
                }
            }
        } finally {
            repositoryCacheMutex.unlock()
        }
    }

    private suspend fun fetchRepositories(onIncomplete: () -> Unit): VmResult<List<GitHubRepository>> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }

        return try {
            val token = secret.useAsString { it.trim() }
            val repositories = mutableListOf<GitHubRepository>()
            var page = 1
            var hasMore = true
            while (hasMore && page <= MAX_PAGES) {
                    val request = Request.Builder()
                        .url("$REPOSITORIES_URL&page=$page")
                        .header("Authorization", "Bearer $token")
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                        .build()
                    when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                        is VmResult.Failure -> {
                            if (repositories.isNotEmpty()) {
                                onIncomplete()
                                return VmResult.Success(repositories)
                            }
                            return response
                        }
                        is VmResult.Success -> {
                            when (val parsed = parseRepositories(response.value)) {
                                is VmResult.Failure -> {
                                    if (repositories.isNotEmpty()) {
                                        onIncomplete()
                                        return VmResult.Success(repositories)
                                    }
                                    return parsed
                                }
                                is VmResult.Success -> {
                                    repositories += parsed.value
                                    hasMore = parsed.value.size == PAGE_SIZE
                                }
                            }
                        }
                    }
                page++
            }
            if (hasMore) onIncomplete()
            VmResult.Success(repositories)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            VmResult.Failure(
                VmError.Network(
                    summary = "Could not load GitHub repositories",
                    reason = exception.message,
                ),
            )
        } finally {
            secret.wipe()
        }
    }

    suspend fun readToken(): VmResult<Secret> {
        val credentialId = preferences.preferences.first().githubTokenCredentialId
            ?: return VmResult.Failure(
                VmError.Validation(
                    summary = "GitHub account not connected",
                    suggestedAction = "Tap 'Continue with GitHub' to sign in cleanly in your browser.",
                ),
            )
        val result = credentialStore.read(credentialId)
        if (result is VmResult.Failure && credentialStore.reference(credentialId) is VmResult.Failure) {
            // Stale credential pointer (e.g., keystore cleared after reinstall/backup restore)
            preferences.setGithubConnection(null, null)
        }
        return result
    }

    private fun parseRepositories(body: String): VmResult<List<GitHubRepository>> = try {
        val json = JSONArray(body)
        VmResult.Success(
            List(json.length()) { index ->
                val repo = json.getJSONObject(index)
                GitHubRepository(
                    id = repo.getLong("id"),
                    fullName = repo.getString("full_name"),
                    description = repo.optString("description").takeIf(String::isNotBlank),
                    cloneUrl = repo.getString("clone_url"),
                    defaultBranch = repo.optString("default_branch").ifBlank { "main" },
                    isPrivate = repo.optBoolean("private"),
                )
            },
        )
    } catch (exception: Exception) {
        VmResult.Failure(
            VmError.Network(
                summary = "GitHub returned an invalid repository list",
                reason = exception.message,
            ),
        )
    }

    private fun encodePath(path: String): String =
        path.trimStart('/').split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    private fun encodeParam(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    suspend fun getFileContent(repoFullName: String, path: String, ref: String? = null): VmResult<String> {
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        val cleanPath = path.trim().removePrefix("/")
        if (cleanPath.isEmpty()) {
            return VmResult.Failure(
                VmError.FileSystem(
                    summary = "Cannot read repository root as a file",
                    reason = "Target path resolves to the repository root directory.",
                    path = path,
                ),
            )
        }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val encodedPath = encodePath(cleanPath)
            val refParam = if (!ref.isNullOrBlank()) "?ref=${encodeParam(ref)}" else ""
            val request = Request.Builder()
                .url("https://api.github.com/repos/$repoFullName/contents/$encodedPath$refParam")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github.raw+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    val body = response.value
                    val trimmed = body.trimStart()
                    if (trimmed.startsWith("[")) {
                        VmResult.Failure(
                            VmError.FileSystem(
                                summary = "Cannot read directory as a file",
                                reason = "Target path '$path' resolves to a directory.",
                                path = path,
                            ),
                        )
                    } else if (trimmed.startsWith("{") && trimmed.contains("\"type\"") && (trimmed.contains("\"submodule\"") || trimmed.contains("\"symlink\""))) {
                        VmResult.Failure(
                            VmError.FileSystem(
                                summary = "Cannot open special Git reference",
                                reason = "Target path '$path' is a Git submodule or symbolic link.",
                                path = path,
                            ),
                        )
                    } else {
                        VmResult.Success(body)
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            VmResult.Failure(
                VmError.Network(
                    summary = "Could not read file from GitHub",
                    reason = exception.message,
                ),
            )
        } finally {
            secret.wipe()
        }
    }

    suspend fun getRepositoryTree(
        repoFullName: String,
        ref: String = "HEAD",
        recursive: Boolean = true,
    ): VmResult<List<GitHubTreeItem>> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val encodedRef = encodeParam(ref)
            val recursiveParam = if (recursive) "?recursive=1" else ""
            val request = Request.Builder()
                .url("https://api.github.com/repos/$repoFullName/git/trees/$encodedRef$recursiveParam")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    val json = org.json.JSONObject(response.value)
                    if (json.optBoolean("truncated")) {
                        return VmResult.Failure(VmError.Network(
                            summary = "GitHub returned an incomplete repository tree",
                            suggestedAction = "Open a specific folder in GitHub or use a checked-out repository.",
                        ))
                    }
                    val treeArray = json.optJSONArray("tree") ?: JSONArray()
                    val items = mutableListOf<GitHubTreeItem>()
                    for (i in 0 until treeArray.length()) {
                        val obj = treeArray.getJSONObject(i)
                        items.add(
                            GitHubTreeItem(
                                path = obj.optString("path"),
                                type = obj.optString("type"),
                                size = obj.optLong("size", 0),
                            ),
                        )
                    }
                    VmResult.Success(items)
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            VmResult.Failure(
                VmError.Network(
                    summary = "Could not fetch repository tree from GitHub",
                    reason = exception.message,
                ),
            )
        } finally {
            secret.wipe()
        }
    }

    suspend fun putFileContent(
        repoFullName: String,
        path: String,
        content: String,
        commitMessage: String,
        branch: String? = null,
    ): VmResult<Unit> {
        val cleanPath = path.trim().removePrefix("/")
        if (cleanPath.isEmpty()) {
            return VmResult.Failure(
                VmError.FileSystem(
                    summary = "Cannot write repository root as a file",
                    reason = "Target path resolves to the repository root directory.",
                    path = path,
                ),
            )
        }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val encodedPath = encodePath(cleanPath)
            val refQuery = if (!branch.isNullOrBlank()) "?ref=${encodeParam(branch)}" else ""
            val metaRequest = Request.Builder()
                .url("https://api.github.com/repos/$repoFullName/contents/$encodedPath$refQuery")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            val existingSha = when (val metaResponse = httpClient.execute(metaRequest, RetryPolicy.NONE)) {
                is VmResult.Success -> {
                    val body = metaResponse.value.trimStart()
                    if (body.startsWith("[")) {
                        return VmResult.Failure(
                            VmError.FileSystem(
                                summary = "Cannot overwrite directory with file content",
                                reason = "Target path '$path' in $repoFullName resolves to a directory.",
                                path = path,
                            ),
                        )
                    }
                    val sha = runCatching {
                        org.json.JSONObject(body).optString("sha").takeIf { it.isNotBlank() }
                    }.getOrNull()
                    if (sha == null) {
                        return VmResult.Failure(
                            VmError.Network(
                                summary = "GitHub did not return a valid file blob SHA for '$path'",
                                reason = body.take(200),
                            ),
                        )
                    }
                    sha
                }
                is VmResult.Failure -> {
                    val err = metaResponse.error
                    if (err is VmError.Network && err.statusCode == 404) {
                        null
                    } else {
                        return metaResponse
                    }
                }
            }

            val encodedContent = android.util.Base64.encodeToString(
                content.toByteArray(StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP,
            )
            val bodyJson = org.json.JSONObject().apply {
                put("message", commitMessage)
                put("content", encodedContent)
                if (existingSha != null) put("sha", existingSha)
                if (!branch.isNullOrBlank()) put("branch", branch)
            }.toString()

            val putRequest = Request.Builder()
                .url("https://api.github.com/repos/$repoFullName/contents/$encodedPath")
                .put(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val putResponse = httpClient.execute(putRequest, RetryPolicy.NONE)) {
                is VmResult.Failure -> putResponse
                is VmResult.Success -> VmResult.Success(Unit)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            VmResult.Failure(
                VmError.Network(
                    summary = "Could not write file to GitHub",
                    reason = exception.message,
                ),
            )
        } finally {
            secret.wipe()
        }
    }

    /** Dispatches a GitHub Actions workflow (e.g. android.yml, build.yml or nightly.yml) to compile APKs in the cloud. */
    suspend fun dispatchWorkflow(
        repoFullName: String,
        workflowFileName: String = "build.yml",
        ref: String = "main",
        inputs: Map<String, String> = emptyMap(),
        exactTarget: Boolean = false,
    ): VmResult<Unit> = dispatchTracked(repoFullName, workflowFileName, ref, inputs, exactTarget).map { Unit }

    suspend fun dispatchTracked(
        repoFullName: String,
        workflowFileName: String,
        ref: String,
        inputs: Map<String, String> = emptyMap(),
        exactTarget: Boolean = true,
    ): VmResult<Long?> {
        if (ref.isBlank()) return VmResult.Failure(VmError.Validation("Select a branch first."))
        if (!repoFullName.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
            return VmResult.Failure(VmError.Validation(summary = "Choose a valid GitHub repository"))
        }
        val targetWorkflow = workflowFileName.substringAfterLast('/')
        if (!targetWorkflow.matches(Regex("[A-Za-z0-9_.-]+"))) {
            return VmResult.Failure(VmError.Validation(summary = "Choose a valid workflow file"))
        }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            if (token.isBlank()) {
                return VmResult.Failure(
                    VmError.Validation(
                        summary = "GitHub token is missing or empty",
                        suggestedAction = "Configure your GitHub Personal Access Token in Settings → GitHub Integration.",
                    ),
                )
            }
            val url = "https://api.github.com/repos/$repoFullName/actions/workflows/$targetWorkflow/dispatches"
            val bodyJson = org.json.JSONObject().apply {
                put("ref", ref)
                if (inputs.isNotEmpty()) {
                    val inObj = org.json.JSONObject()
                    for ((key, value) in inputs) inObj.put(key, value)
                    put("inputs", inObj)
                }
            }.toString()
            val request = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2026-03-10")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Success -> return VmResult.Success(runCatching {
                    org.json.JSONObject(response.value).optLong("workflow_run_id").takeIf { it > 0 }
                }.getOrNull())
                is VmResult.Failure -> {
                    if (exactTarget || response.error is VmError.Authentication) return response
                    return VmResult.Failure(
                        VmError.Network(
                            summary = "Could not dispatch '$targetWorkflow' on $repoFullName",
                            reason = response.error.summary,
                            suggestedAction = when ((response.error as? VmError.Network)?.statusCode) {
                                404 -> "Check that this workflow exists, supports workflow_dispatch, and the selected branch exists."
                                403 -> "Check the token's Actions permissions and the repository's workflow access settings."
                                else -> "Check the workflow's workflow_dispatch trigger and the selected branch."
                            },
                            statusCode = (response.error as? VmError.Network)?.statusCode,
                        ),
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            VmResult.Failure(
                VmError.Network(
                    summary = "Could not dispatch workflow on GitHub",
                    reason = exception.message,
                ),
            )
        } finally {
            secret.wipe()
        }
    }

    suspend fun trackedRun(repo: String, runId: Long, branch: String, workflowId: Long): VmResult<Pair<String, String>> {
        invalidRepoSlugError(repo)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val request = Request.Builder().url("https://api.github.com/repos/$repo/actions/runs/$runId")
                .header("Authorization", "Bearer " + secret.useAsString { it.trim() }).build()
            when (val result = httpClient.execute(request)) {
                is VmResult.Failure -> result
                is VmResult.Success -> {
                    val data = org.json.JSONObject(result.value)
                    if (data.getLong("id") != runId || data.getLong("workflow_id") != workflowId ||
                        data.getString("head_branch") != branch || data.getString("event") != "workflow_dispatch"
                    ) return VmResult.Failure(VmError.Validation("GitHub returned a different build target."))
                    val status = if (data.getString("status") == "completed") data.getString("conclusion")
                        else data.getString("status")
                    VmResult.Success(status to data.getString("head_sha"))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            VmResult.Failure(VmError.Unexpected("Unable to verify the GitHub run."))
        } finally {
            secret.wipe()
        }
    }

    suspend fun downloadArtifact(repo: String, id: Long, destination: File): VmResult<File> {
        invalidRepoSlugError(repo)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val request = Request.Builder().url("https://api.github.com/repos/$repo/actions/artifacts/$id/zip")
                .header("Authorization", "Bearer " + secret.useAsString { it.trim() }).build()
            httpClient.download(request, destination, maxBytes = APK_ARCHIVE_LIMIT)
        } finally {
            secret.wipe()
        }
    }

    suspend fun listWorkflowArtifacts(repoFullName: String, runId: Long): VmResult<List<GitHubArtifact>> {
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = "https://api.github.com/repos/$repoFullName/actions/runs/$runId/artifacts?per_page=100"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    try {
                        val json = org.json.JSONObject(response.value)
                        val artifactsArray = json.optJSONArray("artifacts") ?: org.json.JSONArray()
                        val list = mutableListOf<GitHubArtifact>()
                        for (i in 0 until artifactsArray.length()) {
                            val item = artifactsArray.getJSONObject(i)
                            if (!item.optBoolean("expired", false)) {
                                list.add(
                                    GitHubArtifact(
                                        id = item.getLong("id"),
                                        name = item.getString("name"),
                                        sizeInBytes = item.optLong("size_in_bytes", 0L),
                                        archiveDownloadUrl = item.getString("archive_download_url"),
                                        createdAt = item.optString("created_at", ""),
                                        isExpired = item.optBoolean("expired", false),
                                        digest = item.optString("digest").takeIf { it.startsWith("sha256:") },
                                    ),
                                )
                            }
                        }
                        VmResult.Success(list)
                    } catch (e: Exception) {
                        VmResult.Failure(VmError.Unexpected(summary = "Failed to parse GitHub artifacts: ${e.message}"))
                    }
                }
            }
        } finally {
            secret.wipe()
        }
    }

    /** Lists configured GitHub Actions workflows for a repository. */
    suspend fun listWorkflows(repoFullName: String): VmResult<List<GitHubWorkflow>> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = "https://api.github.com/repos/$repoFullName/actions/workflows"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    try {
                        val json = org.json.JSONObject(response.value)
                        val workflowsArray = json.optJSONArray("workflows") ?: JSONArray()
                        val list = mutableListOf<GitHubWorkflow>()
                        for (i in 0 until workflowsArray.length()) {
                            val item = workflowsArray.getJSONObject(i)
                            list.add(
                                GitHubWorkflow(
                                    id = item.getLong("id"),
                                    name = item.optString("name", "Workflow"),
                                    path = item.optString("path", ""),
                                    state = item.optString("state", "active"),
                                    badgeUrl = item.optString("badge_url").takeIf { it.isNotBlank() },
                                ),
                            )
                        }
                        VmResult.Success(list)
                    } catch (e: Exception) {
                        VmResult.Failure(VmError.Unexpected(summary = "Failed to parse GitHub workflows: ${e.message}"))
                    }
                }
            }
        } finally {
            secret.wipe()
        }
    }

    /** Lists recent workflow execution runs for a repository. */
    suspend fun listWorkflowRuns(
        repoFullName: String,
        workflowId: String? = null,
        perPage: Int = 15,
    ): VmResult<List<GitHubWorkflowRun>> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = if (!workflowId.isNullOrBlank()) {
                "https://api.github.com/repos/$repoFullName/actions/workflows/$workflowId/runs?per_page=$perPage"
            } else {
                "https://api.github.com/repos/$repoFullName/actions/runs?per_page=$perPage"
            }
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    try {
                        val json = org.json.JSONObject(response.value)
                        val runsArray = json.optJSONArray("workflow_runs") ?: JSONArray()
                        val list = mutableListOf<GitHubWorkflowRun>()
                        for (i in 0 until runsArray.length()) {
                            val item = runsArray.getJSONObject(i)
                            list.add(
                                GitHubWorkflowRun(
                                    id = item.getLong("id"),
                                    name = item.optString("name", "Workflow Run"),
                                    displayTitle = item.optString("display_title", item.optString("name", "Run #${item.optInt("run_number")}")),
                                    headBranch = item.optString("head_branch", "main"),
                                    status = item.optString("status", "unknown"),
                                    conclusion = item.optString("conclusion").takeIf { it.isNotBlank() && it != "null" },
                                    runNumber = item.optInt("run_number", 0),
                                    event = item.optString("event", "workflow_dispatch"),
                                    htmlUrl = item.optString("html_url", ""),
                                    createdAt = item.optString("created_at", ""),
                                    updatedAt = item.optString("updated_at", ""),
                                    workflowId = item.optLong("workflow_id").takeIf { it > 0 },
                                ),
                            )
                        }
                        VmResult.Success(list)
                    } catch (e: Exception) {
                        VmResult.Failure(VmError.Unexpected(summary = "Failed to parse GitHub workflow runs: ${e.message}"))
                    }
                }
            }
        } finally {
            secret.wipe()
        }
    }

    /** Lists jobs and steps for a specific workflow execution run. */
    suspend fun getWorkflowRunJobs(repoFullName: String, runId: Long): VmResult<List<GitHubWorkflowJob>> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = "https://api.github.com/repos/$repoFullName/actions/runs/$runId/jobs"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    try {
                        val json = org.json.JSONObject(response.value)
                        val jobsArray = json.optJSONArray("jobs") ?: JSONArray()
                        val list = mutableListOf<GitHubWorkflowJob>()
                        for (i in 0 until jobsArray.length()) {
                            val jobObj = jobsArray.getJSONObject(i)
                            val stepsArray = jobObj.optJSONArray("steps") ?: JSONArray()
                            val stepsList = mutableListOf<GitHubWorkflowStep>()
                            for (s in 0 until stepsArray.length()) {
                                val stepObj = stepsArray.getJSONObject(s)
                                stepsList.add(
                                    GitHubWorkflowStep(
                                        name = stepObj.optString("name", "Step $s"),
                                        status = stepObj.optString("status", ""),
                                        conclusion = stepObj.optString("conclusion").takeIf { it.isNotBlank() && it != "null" },
                                        number = stepObj.optInt("number", s + 1),
                                    ),
                                )
                            }
                            list.add(
                                GitHubWorkflowJob(
                                    id = jobObj.getLong("id"),
                                    runId = runId,
                                    name = jobObj.optString("name", "Job"),
                                    status = jobObj.optString("status", ""),
                                    conclusion = jobObj.optString("conclusion").takeIf { it.isNotBlank() && it != "null" },
                                    steps = stepsList,
                                ),
                            )
                        }
                        VmResult.Success(list)
                    } catch (e: Exception) {
                        VmResult.Failure(VmError.Unexpected(summary = "Failed to parse GitHub workflow jobs: ${e.message}"))
                    }
                }
            }
        } finally {
            secret.wipe()
        }
    }

    /** Only check repository-level secret names. No values are returned by GitHub. */
    suspend fun signingSecretNames(repo: String): VmResult<Set<String>> {
        invalidRepoSlugError(repo)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        try {
            val request = Request.Builder()
                .url("https://api.github.com/repos/$repo/actions/secrets?per_page=100")
                .header("Authorization", "Bearer " + secret.useAsString { it.trim() })
                .header("Accept", "application/vnd.github+json").build()
            return when (val result = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> result
                is VmResult.Success -> try {
                    val json = org.json.JSONObject(result.value)
                    val list = json.getJSONArray("secrets")
                    require(json.getInt("total_count") == list.length())
                    VmResult.Success((0 until list.length()).map { list.getJSONObject(it).getString("name").uppercase() }.toSet())
                } catch (_: org.json.JSONException) {
                    VmResult.Failure(VmError.Unexpected(summary = "Could not read secret names"))
                } catch (_: IllegalArgumentException) {
                    VmResult.Failure(VmError.Unexpected(summary = "Incomplete secret list"))
                }
            }
        } finally {
            secret.wipe()
        }
    }

    /** Fetches the build/execution logs for a specific GitHub Actions job. */
    suspend fun getWorkflowJobLogs(repoFullName: String, jobId: Long, forDiagnosis: Boolean = false): VmResult<String> {
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = "https://api.github.com/repos/$repoFullName/actions/jobs/$jobId/logs"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> {
                    if (forDiagnosis) return VmResult.Success(response.value.takeLast(512 * 1024))
                    val lines = response.value.lines()
                    val truncated = if (lines.size > 150) {
                        "... (${lines.size - 150} earlier log lines omitted) ...\n" + lines.takeLast(150).joinToString("\n")
                    } else {
                        response.value
                    }
                    VmResult.Success(truncated)
                }
            }
        } finally {
            secret.wipe()
        }
    }

    /** Re-runs an entire workflow run. */
    suspend fun rerunWorkflowRun(repoFullName: String, runId: Long): VmResult<Unit> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = "https://api.github.com/repos/$repoFullName/actions/runs/$runId/rerun"
            val body = "".toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(url)
                .post(body)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> VmResult.Success(Unit)
            }
        } finally {
            secret.wipe()
        }
    }

    /** Cancels an active or in-progress workflow run. */
    suspend fun cancelWorkflowRun(repoFullName: String, runId: Long): VmResult<Unit> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val url = "https://api.github.com/repos/$repoFullName/actions/runs/$runId/cancel"
            val body = "".toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(url)
                .post(body)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                is VmResult.Failure -> response
                is VmResult.Success -> VmResult.Success(Unit)
            }
        } finally {
            secret.wipe()
        }
    }

    /** Commits a production-ready Android CI/CD workflow YAML to .github/workflows/android.yml. */
    suspend fun createDefaultAndroidWorkflow(repoFullName: String, branch: String = "main"): VmResult<Unit> {
        val tree = when (val result = getRepositoryTree(repoFullName, branch)) {
            is VmResult.Failure -> return result
            is VmResult.Success -> result.value
        }
        if (androidProjectKind(tree.filter { it.type == "blob" }.map { it.path }) != AndroidProjectKind.ROOT_GRADLE) {
            return VmResult.Failure(
                VmError.Validation(
                    summary = "The default workflow requires a root Gradle wrapper",
                    suggestedAction = "Select a repository with a root Gradle wrapper and build files, or configure a workflow for this repository's language.",
                ),
            )
        }
        val workflowYaml = """
            name: Android CI / CD Build

            on:
              push:
                branches: [ $branch ]
              pull_request:
                branches: [ $branch ]
              workflow_dispatch:

            jobs:
              build:
                name: Assemble APK
                runs-on: ubuntu-latest
                steps:
                  - name: Checkout Repository
                    uses: actions/checkout@v4

                  - name: Set up JDK 17
                    uses: actions/setup-java@v4
                    with:
                      distribution: 'temurin'
                      java-version: '17'

                  - name: Setup Gradle
                    uses: gradle/actions/setup-gradle@v3

                  - name: Make gradlew executable
                    run: test -f ./gradlew || { echo "::error::Gradle wrapper is missing at the repository root"; exit 1; }; chmod +x ./gradlew

                  - name: Build Debug APK
                    run: ./gradlew assembleDebug --no-daemon --stacktrace

                  - name: Upload Build Artifacts
                    uses: actions/upload-artifact@v4
                    with:
                      name: app-debug-apk
                      path: '**/build/outputs/apk/debug/*.apk'
                      retention-days: 7
        """.trimIndent()

        return putFileContent(
            repoFullName = repoFullName,
            path = ".github/workflows/android.yml",
            content = workflowYaml,
            commitMessage = "ci: add GitHub Actions Android CI/CD pipeline",
            branch = branch,
        )
    }

    /**
     * Downloads and unpacks a GitHub repository archive directly into local phone storage.
     * Strips the outer archive directory so the project files sit cleanly in [destinationDirectory].
     */
    suspend fun cloneRepositoryToPhone(
        repoFullName: String,
        destinationDirectory: File,
        ref: String? = null,
        allowUnauthenticatedPublicFallback: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): VmResult<File> = withContext(Dispatchers.IO) {
        phoneWorkspaceLock.withLock {
            clonePhoneArchive(repoFullName, destinationDirectory, ref, allowUnauthenticatedPublicFallback, onProgress)
        }
    }

    private suspend fun clonePhoneArchive(
        repoFullName: String,
        destinationDirectory: File,
        ref: String?,
        allowUnauthenticatedPublicFallback: Boolean,
        onProgress: (String) -> Unit,
    ): VmResult<File> {
        if (destinationDirectory.exists()) {
            return VmResult.Failure(VmError.Validation("This folder already exists. Open it or choose a new folder."))
        }
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> if (allowUnauthenticatedPublicFallback) null else return result
        }

        val parentDir = destinationDirectory.absoluteFile.parentFile!!
        if (!parentDir.exists()) parentDir.mkdirs()
        val tempZip = File(parentDir, "${destinationDirectory.name}_${System.currentTimeMillis()}.zip")

        return try {
            val token = secret?.useAsString { it.trim() }
            val cleanRef = ref?.trim()?.takeIf { it.isNotEmpty() }
            val url = when {
                !token.isNullOrBlank() && cleanRef != null ->
                    "https://api.github.com/repos/$repoFullName/zipball/$cleanRef"
                !token.isNullOrBlank() ->
                    "https://api.github.com/repos/$repoFullName/zipball"
                else ->
                    "https://github.com/$repoFullName/archive/refs/heads/${cleanRef ?: "main"}.zip"
            }

            onProgress("Downloading repository archive from GitHub...")
            val requestBuilder = Request.Builder().url(url)
            if (!token.isNullOrBlank()) {
                requestBuilder
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
            }

            when (val downloadResult = httpClient.download(requestBuilder.build(), tempZip)) {
                is VmResult.Failure -> downloadResult
                is VmResult.Success -> {
                    onProgress("Unpacking files into phone storage...")
                    val fileCount = importPhoneArchive(tempZip, destinationDirectory, repoFullName, cleanRef ?: "main")
                    onProgress("Unpacked $fileCount files to phone memory.")
                    VmResult.Success(destinationDirectory)
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            VmResult.Failure(
                VmError.FileSystem(
                    summary = "Failed to unpack repository to phone memory",
                    path = destinationDirectory.absolutePath,
                    reason = exception.message,
                ),
            )
        } finally {
            tempZip.delete()
            secret?.wipe()
        }
    }

    fun scanLocalChanges(destinationDirectory: File): List<LocalFileChange> =
        scanPhoneSnapshot(destinationDirectory).changes

    suspend fun syncPhoneRepositoryToGitHub(
        repoDirectory: File,
        commitMessage: String,
        branch: String? = null,
        reviewedChanges: List<LocalFileChange>? = null,
        reviewedRepo: String? = null,
        onProgress: (String) -> Unit = {},
    ): VmResult<GitHubSyncResult> = withContext(Dispatchers.IO) {
        phoneWorkspaceLock.withLock {
            try {
                syncPhoneSnapshot(repoDirectory, commitMessage, branch, reviewedChanges, reviewedRepo, onProgress)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: VmErrorException) {
                VmResult.Failure(error.error)
            } catch (error: Exception) {
                VmResult.Failure(VmError.Unexpected(summary = error.message ?: "Could not sync the phone workspace"))
            }
        }
    }

    private suspend fun syncPhoneSnapshot(
        root: File,
        message: String,
        branch: String?,
        reviewedChanges: List<LocalFileChange>?,
        reviewedRepo: String?,
        onProgress: (String) -> Unit,
    ): VmResult<GitHubSyncResult> {
        val marker = File(root, WORKSPACE_MARKER)
        val metadata = org.json.JSONObject(marker.readText())
        val repo = metadata.getString("repoFullName")
        invalidRepoSlugError(repo)?.let { return VmResult.Failure(it) }
        val target = metadata.optString("branch").ifBlank { "main" }
        require(branch.isNullOrBlank() || branch == target) { "This phone copy belongs to $target. Select that branch to sync." }
        onProgress("Checking local changes…")
        val snapshot = scanPhoneSnapshot(root)
        val changes = snapshot.changes
        if ((reviewedRepo != null && repo != reviewedRepo) ||
            (reviewedChanges != null && changes.toSet() != reviewedChanges.toSet())
        ) {
            return VmResult.Failure(VmError.Validation("The file list changed. Review the updated list before pushing."))
        }
        if (changes.isEmpty()) {
            return VmResult.Success(GitHubSyncResult(repo, target, null, 0, "No changes to commit."))
        }
        val secret = readToken().getOrThrow()
        try {
            val token = secret.useAsString { it.trim() }
            val commit = pushPhoneSnapshot(snapshot, encodePath(target), message, onProgress) { method, path, body ->
                val request = Request.Builder()
                    .url("https://api.github.com/repos/$repo/git/$path")
                    .method(method, body?.toString()?.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .build()
                Json.parseToJsonElement(httpClient.execute(request, RetryPolicy.NONE).getOrThrow()).jsonObject
            }
            metadata.put("lastSyncedAtMillis", System.currentTimeMillis())
            metadata.put("lastCommitSha", commit)
            savePhoneMarker(root, metadata.toString())
            savePhoneIndex(root, snapshot.current)
            return VmResult.Success(GitHubSyncResult(repo, target, commit, changes.size,
                "Synced ${changes.size} files to $repo on $target"))
        } finally {
            secret.wipe()
        }
    }

    /**
     * Lists directories on phone storage that have been cloned from GitHub.
     */
    fun listClonedRepositories(baseProjectsDir: File): List<File> {
        if (!baseProjectsDir.exists() || !baseProjectsDir.isDirectory) return emptyList()
        return baseProjectsDir.listFiles()?.filter { dir ->
            dir.isDirectory && File(dir, ".github_workspace.json").exists()
        } ?: emptyList()
    }

    suspend fun requestDeviceCode(
        clientId: String = DEFAULT_DEVICE_CLIENT_ID,
        bypassOfflineCheck: Boolean = false,
    ): VmResult<GitHubDeviceAuth> {
        val formBody = okhttp3.FormBody.Builder()
            .add("client_id", clientId)
            .add("scope", "repo read:user workflow")
            .build()
        val request = Request.Builder()
            .url("https://github.com/login/device/code")
            .post(formBody)
            .header("Accept", "application/json")
            .build()

        return when (val response = httpClient.execute(request, RetryPolicy.NONE, bypassOfflineCheck)) {
            is VmResult.Failure -> response
            is VmResult.Success -> {
                try {
                    val json = org.json.JSONObject(response.value)
                    if (json.has("error")) {
                        VmResult.Failure(
                            VmError.Network(
                                summary = "GitHub device code request failed",
                                reason = json.optString("error_description", json.getString("error")),
                            ),
                        )
                    } else {
                        VmResult.Success(
                            GitHubDeviceAuth(
                                deviceCode = json.getString("device_code"),
                                userCode = json.getString("user_code"),
                                verificationUri = json.optString("verification_uri", "https://github.com/login/device"),
                                expiresInSeconds = json.optInt("expires_in", 900),
                                intervalSeconds = json.optInt("interval", 5),
                            ),
                        )
                    }
                } catch (e: Exception) {
                    VmResult.Failure(
                        VmError.Unexpected(summary = "Failed to parse GitHub device authorization response: ${e.message}"),
                    )
                }
            }
        }
    }

    suspend fun pollDeviceToken(clientId: String = DEFAULT_DEVICE_CLIENT_ID, deviceCode: String): VmResult<GitHubDevicePollResult> {
        val formBody = okhttp3.FormBody.Builder()
            .add("client_id", clientId)
            .add("device_code", deviceCode)
            .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
            .build()
        val request = Request.Builder()
            .url("https://github.com/login/oauth/access_token")
            .post(formBody)
            .header("Accept", "application/json")
            .build()

        return when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
            is VmResult.Failure -> response
            is VmResult.Success -> {
                try {
                    val json = org.json.JSONObject(response.value)
                    if (json.has("access_token")) {
                        val token = json.getString("access_token")
                        VmResult.Success(GitHubDevicePollResult.Success(token))
                    } else {
                        val error = json.optString("error")
                        when (error) {
                            "authorization_pending" -> VmResult.Success(GitHubDevicePollResult.Pending)
                            "slow_down" -> VmResult.Success(
                                GitHubDevicePollResult.SlowDown(
                                    intervalSeconds = json.optInt("interval").takeIf { it > 0 },
                                ),
                            )
                            else -> {
                                val desc = json.optString("error_description", error)
                                VmResult.Success(GitHubDevicePollResult.Error(desc))
                            }
                        }
                    }
                } catch (e: Exception) {
                    VmResult.Failure(
                        VmError.Unexpected(summary = "Failed to parse GitHub token polling response: ${e.message}"),
                    )
                }
            }
        }
    }

    private fun invalidRepoSlugError(repoFullName: String): VmError? {
        val trimmed = repoFullName.trim()
        if (REPO_SLUG_REGEX.matches(trimmed) && !trimmed.contains("..")) return null
        return VmError.Unexpected(
            summary = "Invalid GitHub repository slug '$repoFullName'; expected 'owner/repo'",
        )
    }

    private companion object {
        val REPO_SLUG_REGEX = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
        const val DEFAULT_DEVICE_CLIENT_ID = "Ov23linRe0v10vxdEASC"
        const val PAGE_SIZE = 100
        const val MAX_PAGES = 10
        const val USER_URL = "https://api.github.com/user"
        const val REPOSITORIES_URL =
            "https://api.github.com/user/repos?sort=updated&per_page=$PAGE_SIZE&affiliation=owner,collaborator,organization_member"
    }
}
