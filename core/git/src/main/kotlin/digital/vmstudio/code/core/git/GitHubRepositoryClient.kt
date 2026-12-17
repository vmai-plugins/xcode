package digital.vmstudio.code.core.git

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

/** GitHub API constants. */
internal const val MAX_PAGES = 10
internal const val PAGE_SIZE = 100
internal const val REPOSITORIES_URL = "https://api.github.com/user/repos?per_page=$PAGE_SIZE&sort=updated"
internal const val USER_URL = "https://api.github.com/user"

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

    suspend fun repositories(forceRefresh: Boolean = false): VmResult<List<GitHubRepository>> {
        repositoryCacheMutex.lock()
        try {
            val credentialId = preferences.preferences.first().githubTokenCredentialId
            if (!forceRefresh && credentialId != null && credentialId == cachedCredentialId) {
                cachedRepositories?.let { return VmResult.Success(it) }
            }

            return when (val result = fetchRepositories()) {
                is VmResult.Failure -> result
                is VmResult.Success -> {
                    cachedCredentialId = credentialId
                    cachedRepositories = result.value
                    result
                }
            }
        } finally {
            repositoryCacheMutex.unlock()
        }
    }

    private suspend fun fetchRepositories(): VmResult<List<GitHubRepository>> {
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
                            // If we already loaded at least one page, return what we have rather than total failure
                            if (repositories.isNotEmpty()) return VmResult.Success(repositories)
                            return response
                        }
                        is VmResult.Success -> {
                            when (val parsed = parseRepositories(response.value)) {
                                is VmResult.Failure -> {
                                    if (repositories.isNotEmpty()) return VmResult.Success(repositories)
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
                    description = repo.optString("description").takeUnless { repo.isNull("description") || it.isBlank() },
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

    /** Returns a validation error if [repoFullName] is not a valid `owner/repo` slug. */
    private fun invalidRepoSlugError(repoFullName: String): VmError? {
        val parts = repoFullName.trim().split('/')
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return VmError.Validation(
                summary = "Invalid repository name",
                reason = "'$repoFullName' is not in the expected `owner/repo` format.",
            )
        }
        return null
    }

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
    ): VmResult<Unit> = putFileContent(
        repoFullName,
        path,
        content.toByteArray(StandardCharsets.UTF_8),
        commitMessage,
        branch,
    )

    private suspend fun putFileContent(
        repoFullName: String,
        path: String,
        content: ByteArray,
        commitMessage: String,
        branch: String?,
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

            val encodedContent = android.util.Base64.encodeToString(content, android.util.Base64.NO_WRAP)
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
    ): VmResult<Unit> {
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
            // Candidate targets: Android repositories commonly name their workflow android.yml, build.yml, or release.yml
            val baseName = workflowFileName.substringAfterLast('/')
            val workflowCandidates = if (exactTarget) listOf(baseName) else listOf(baseName, "android.yml", "build.yml", "ci.yml", "release.yml", "nightly.yml", "main.yml").distinct()
            val refCandidates = if (exactTarget) listOf(ref) else listOf(ref, "main", "master").distinct()

            var lastFailure: VmResult.Failure? = null
            for (targetRef in refCandidates) {
                for (target in workflowCandidates) {
                    val url = "https://api.github.com/repos/$repoFullName/actions/workflows/${encodeParam(target)}/dispatches"
                    val bodyJson = org.json.JSONObject().apply {
                        put("ref", targetRef)
                        if (inputs.isNotEmpty()) {
                            val inObj = org.json.JSONObject()
                            for ((k, v) in inputs) inObj.put(k, v)
                            put("inputs", inObj)
                        }
                    }.toString()

                    val request = Request.Builder()
                        .url(url)
                        .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .header("Authorization", "Bearer $token")
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                        .build()

                    when (val response = httpClient.execute(request, RetryPolicy.NONE)) {
                        is VmResult.Success -> return VmResult.Success(Unit)
                        is VmResult.Failure -> {
                            if (exactTarget) return response
                            lastFailure = response
                            if (response.error is VmError.Authentication) {
                                return response
                            }
                        }
                    }
                }
            }
            val baseError = lastFailure?.error
            VmResult.Failure(
                VmError.Network(
                    summary = "Could not dispatch cloud build on GitHub Actions",
                    reason = (baseError as? VmError.Network)?.reason ?: baseError?.summary ?: "GitHub API returned an error.",
                    suggestedAction = "Ensure your GitHub repository has an active GitHub Actions workflow and your token has 'workflow' scope.",
                    statusCode = (baseError as? VmError.Network)?.statusCode,
                ),
            )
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

    suspend fun listBranches(repoFullName: String): VmResult<List<String>> {
        val requestPath = "branches?per_page=100"
        return readRepositoryJson(repoFullName, requestPath).mapGitHubJson { payload ->
            val branches = JSONArray(payload)
            List(branches.length()) { branches.getJSONObject(it).getString("name") }
        }
    }

    private suspend fun readRepositoryJson(repoFullName: String, path: String): VmResult<String> {
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        val credential = readToken()
        val secret = when (credential) {
            is VmResult.Success -> credential.value
            is VmResult.Failure -> return credential
        }
        return try {
            val request = Request.Builder().url("https://api.github.com/repos/$repoFullName/$path")
                .header("Authorization", "Bearer ${secret.useAsString { it.trim() }}")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            httpClient.execute(request, RetryPolicy.NONE)
        } finally {
            secret.wipe()
        }
    }

    private inline fun <T> VmResult<String>.mapGitHubJson(parse: (String) -> T): VmResult<T> = when (this) {
        is VmResult.Failure -> this
        is VmResult.Success -> try {
            VmResult.Success(parse(value))
        } catch (_: org.json.JSONException) {
            VmResult.Failure(VmError.Network(summary = "GitHub returned invalid data"))
        }
    }

    suspend fun downloadWorkflowArtifact(repoFullName: String, artifactId: Long, destination: File): VmResult<File> {
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        require(artifactId > 0)
        val credential = readToken()
        val secret = when (credential) {
            is VmResult.Success -> credential.value
            is VmResult.Failure -> return credential
        }
        return try {
            // Build the authenticated URL locally. OkHttp drops Authorization on cross-host redirects.
            val request = Request.Builder()
                .url("https://api.github.com/repos/$repoFullName/actions/artifacts/$artifactId/zip")
                .header("Authorization", "Bearer ${secret.useAsString { it.trim() }}")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            httpClient.download(request, destination, maxBytes = 256L * 1024 * 1024)
        } finally {
            secret.wipe()
        }
    }

    /** Lists published workflow build artifacts for a repository from GitHub Actions. */
    suspend fun listWorkflowArtifacts(repoFullName: String, runId: Long? = null): VmResult<List<GitHubArtifact>> {
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> return result
        }
        return try {
            val token = secret.useAsString { it.trim() }
            val scope = runId?.let { "/runs/$it" }.orEmpty()
            val url = "https://api.github.com/repos/$repoFullName/actions$scope/artifacts?per_page=100"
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

    /** Fetches the build/execution logs for a specific GitHub Actions job. */
    suspend fun getWorkflowJobLogs(repoFullName: String, jobId: Long): VmResult<String> {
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
                    uses: gradle/actions/setup-gradle@v4

                  - name: Make gradlew executable
                    run: chmod +x ./gradlew

                  - name: Build Debug APK
                    run: ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace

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
    ): VmResult<File> {
        invalidRepoSlugError(repoFullName)?.let { return VmResult.Failure(it) }
        val secret = when (val result = readToken()) {
            is VmResult.Success -> result.value
            is VmResult.Failure -> if (allowUnauthenticatedPublicFallback) null else return result
        }

        val parentDir = destinationDirectory.parentFile ?: destinationDirectory
        if (!parentDir.exists()) parentDir.mkdirs()
        val tempZip = File(parentDir, "${destinationDirectory.name}_${System.currentTimeMillis()}.zip")
        val stagingDir = File(parentDir, ".stage_${System.currentTimeMillis()}_${destinationDirectory.name}")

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
                    stagingDir.mkdirs()

                    var fileCount = 0
                    var entryCount = 0
                    var totalDecompressedBytes = 0L
                    val indexJson = org.json.JSONObject()

                    ZipInputStream(FileInputStream(tempZip)).use { zipIn ->
                        var entry = zipIn.nextEntry
                        val buffer = ByteArray(16 * 1024)
                        while (entry != null) {
                            entryCount++
                            if (entryCount > MAX_ZIP_ENTRIES) {
                                throw java.io.IOException("Archive contains too many entries (exceeds $MAX_ZIP_ENTRIES)")
                            }
                            val entryPath = entry.name.replace('\\', '/')
                            val segments = entryPath.split('/', limit = 2)
                            if (segments.size > 1 && segments[1].isNotBlank()) {
                                val relativePath = segments[1]
                                val candidate = safeZipEntryFile(stagingDir, relativePath)
                                if (candidate != null) {
                                    if (entry.isDirectory) {
                                        candidate.mkdirs()
                                    } else {
                                        candidate.parentFile?.mkdirs()
                                        FileOutputStream(candidate).use { out ->
                                            while (true) {
                                                val read = zipIn.read(buffer)
                                                if (read < 0) break
                                                totalDecompressedBytes += read
                                                if (totalDecompressedBytes > MAX_ZIP_DECOMPRESSED_BYTES) {
                                                    throw java.io.IOException("Archive exceeds uncompressed limit of 500 MB")
                                                }
                                                out.write(buffer, 0, read)
                                            }
                                        }
                                        fileCount++
                                        indexJson.put(relativePath, candidate.lastModified())
                                    }
                                }
                            }
                            zipIn.closeEntry()
                            entry = zipIn.nextEntry
                        }
                    }

                    if (destinationDirectory.exists()) {
                        destinationDirectory.deleteRecursively()
                    }
                    if (!stagingDir.renameTo(destinationDirectory)) {
                        destinationDirectory.mkdirs()
                        stagingDir.copyRecursively(destinationDirectory, overwrite = true)
                        stagingDir.deleteRecursively()
                    }

                    // The fallback copy can assign new modification times after extraction.
                    for (relativePath in indexJson.keys().asSequence().toList()) {
                        indexJson.put(relativePath, File(destinationDirectory, relativePath).lastModified())
                    }
                    val indexFile = File(destinationDirectory, ".github_index.json")
                    indexFile.writeText(indexJson.toString())

                    val markerFile = File(destinationDirectory, ".github_workspace.json")
                    markerFile.writeText(
                        """
                        {
                            "repoFullName": "$repoFullName",
                            "branch": "${cleanRef ?: "main"}",
                            "clonedAtMillis": ${System.currentTimeMillis()},
                            "fileCount": $fileCount
                        }
                        """.trimIndent(),
                    )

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
            if (tempZip.exists()) tempZip.delete()
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            secret?.wipe()
        }
    }

    /**
     * Scans a local phone repository directory for files that have been created, modified,
     * or deleted relative to the initial clone snapshot (.github_index.json).
     */
    fun scanLocalChanges(destinationDirectory: File): List<LocalFileChange> {
        val workspaceMarker = File(destinationDirectory, ".github_workspace.json")
        if (!workspaceMarker.exists()) return emptyList()

        val indexFile = File(destinationDirectory, ".github_index.json")
        val indexMap = mutableMapOf<String, Long>()
        if (indexFile.exists()) {
            val text = indexFile.readText()
            Regex("\"([^\"]+)\"\\s*:\\s*(\\d+)").findAll(text).forEach { match ->
                val key = match.groupValues[1]
                val value = match.groupValues[2].toLongOrNull() ?: 0L
                indexMap[key] = value
            }
        }

        val changes = mutableListOf<LocalFileChange>()
        val seenPaths = mutableSetOf<String>()

        destinationDirectory.walkTopDown().forEach { file ->
            if (file.isFile) {
                val relPath = file.relativeTo(destinationDirectory).path.replace('\\', '/')
                if (relPath != ".github_workspace.json" &&
                    relPath != ".github_index.json" &&
                    !relPath.startsWith(".git/") &&
                    !relPath.startsWith("build/") &&
                    !relPath.startsWith(".gradle/") &&
                    !relPath.startsWith(".idea/")
                ) {
                    seenPaths.add(relPath)
                    val originalTimestamp = indexMap[relPath]
                    if (originalTimestamp == null) {
                        changes.add(LocalFileChange(relPath, LocalFileChange.ChangeType.ADDED, file))
                    } else if (file.lastModified() > originalTimestamp + 1000L) {
                        changes.add(LocalFileChange(relPath, LocalFileChange.ChangeType.MODIFIED, file))
                    }
                }
            }
        }

        for ((indexedPath, _) in indexMap) {
            if (!seenPaths.contains(indexedPath)) {
                changes.add(LocalFileChange(indexedPath, LocalFileChange.ChangeType.DELETED, null))
            }
        }

        return changes
    }

    /**
     * Commits and pushes local file modifications from phone memory directly to GitHub
     * using the GitHub Git Database API with zero VPS, SSH, or Termux dependency.
     */
    suspend fun syncPhoneRepositoryToGitHub(
        repoDirectory: File,
        commitMessage: String,
        branch: String? = null,
        onProgress: (String) -> Unit = {},
    ): VmResult<GitHubSyncResult> {
        val workspaceMarker = File(repoDirectory, ".github_workspace.json")
        if (!workspaceMarker.exists()) {
            return VmResult.Failure(
                VmError.FileSystem(
                    summary = "Not a valid phone-cloned GitHub workspace",
                    path = repoDirectory.absolutePath,
                    reason = "Missing .github_workspace.json",
                ),
            )
        }

        val wsJson = try {
            org.json.JSONObject(workspaceMarker.readText())
        } catch (e: Exception) {
            return VmResult.Failure(
                VmError.FileSystem(
                    summary = "Corrupt workspace metadata",
                    path = workspaceMarker.absolutePath,
                    reason = e.message,
                ),
            )
        }

        val repoFullName = wsJson.optString("repoFullName")
        if (repoFullName.isBlank()) {
            return VmResult.Failure(
                VmError.FileSystem(
                    summary = "Invalid repository metadata",
                    path = workspaceMarker.absolutePath,
                    reason = "Missing repoFullName in workspace metadata",
                ),
            )
        }
        val targetBranch = branch?.takeIf { it.isNotBlank() }
            ?: wsJson.optString("branch").takeIf { it.isNotBlank() }
            ?: "main"

        onProgress("Scanning for modified files on phone...")
        val changes = scanLocalChanges(repoDirectory)
        if (changes.isEmpty()) {
            return VmResult.Success(
                GitHubSyncResult(
                    repoFullName = repoFullName,
                    branch = targetBranch,
                    commitSha = null,
                    filesChanged = 0,
                    message = "Working tree clean; no changes to commit.",
                ),
            )
        }

        val secret = when (val tokenRes = readToken()) {
            is VmResult.Success -> tokenRes.value
            is VmResult.Failure -> return tokenRes
        }

        return try {
            val token = secret.useAsString { it.trim() }

            // 1. Try atomic Git Database Trees API
            onProgress("Querying latest branch ref on GitHub...")
            val refUrl = "https://api.github.com/repos/$repoFullName/git/ref/heads/${encodeParam(targetBranch)}"
            val refReq = Request.Builder()
                .url(refUrl)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            val refResp = httpClient.execute(refReq, RetryPolicy.NONE)
            val headSha = when (refResp) {
                is VmResult.Success -> runCatching {
                    org.json.JSONObject(refResp.value).getJSONObject("object").getString("sha")
                }.getOrNull()
                is VmResult.Failure -> null
            }

            var committedSha: String? = null

            if (headSha != null) {
                // Get commit to find base_tree
                val commitReq = Request.Builder()
                    .url("https://api.github.com/repos/$repoFullName/git/commits/$headSha")
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .build()

                val commitResp = httpClient.execute(commitReq, RetryPolicy.NONE)
                val baseTreeSha = when (commitResp) {
                    is VmResult.Success -> runCatching {
                        org.json.JSONObject(commitResp.value).getJSONObject("tree").getString("sha")
                    }.getOrNull()
                    is VmResult.Failure -> null
                }

                if (baseTreeSha != null) {
                    val treeArray = org.json.JSONArray()
                    var uploadError: VmError? = null

                    for ((idx, change) in changes.withIndex()) {
                        onProgress("Uploading file ${idx + 1}/${changes.size}: ${change.relativePath}")
                        if (change.type == LocalFileChange.ChangeType.DELETED) {
                            treeArray.put(
                                org.json.JSONObject().apply {
                                    put("path", change.relativePath)
                                    put("mode", "100644")
                                    put("type", "blob")
                                    put("sha", org.json.JSONObject.NULL)
                                },
                            )
                            continue
                        }

                        val fileBytes = change.file?.readBytes() ?: ByteArray(0)
                        val base64Content = android.util.Base64.encodeToString(fileBytes, android.util.Base64.NO_WRAP)
                        val blobBody = org.json.JSONObject().apply {
                            put("content", base64Content)
                            put("encoding", "base64")
                        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

                        val blobReq = Request.Builder()
                            .url("https://api.github.com/repos/$repoFullName/git/blobs")
                            .post(blobBody)
                            .header("Authorization", "Bearer $token")
                            .header("Accept", "application/vnd.github+json")
                            .header("X-GitHub-Api-Version", "2022-11-28")
                            .build()

                        when (val blobResp = httpClient.execute(blobReq, RetryPolicy.NONE)) {
                            is VmResult.Failure -> {
                                uploadError = blobResp.error
                                break
                            }
                            is VmResult.Success -> {
                                val blobSha = org.json.JSONObject(blobResp.value).getString("sha")
                                treeArray.put(
                                    org.json.JSONObject().apply {
                                        put("path", change.relativePath)
                                        put("mode", "100644")
                                        put("type", "blob")
                                        put("sha", blobSha)
                                    },
                                )
                            }
                        }
                    }

                    if (uploadError == null && treeArray.length() == changes.size) {
                        onProgress("Assembling Git Tree on GitHub...")
                        val treeBody = org.json.JSONObject().apply {
                            put("base_tree", baseTreeSha)
                            put("tree", treeArray)
                        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

                        val treeReq = Request.Builder()
                            .url("https://api.github.com/repos/$repoFullName/git/trees")
                            .post(treeBody)
                            .header("Authorization", "Bearer $token")
                            .header("Accept", "application/vnd.github+json")
                            .header("X-GitHub-Api-Version", "2022-11-28")
                            .build()

                        val treeResp = httpClient.execute(treeReq, RetryPolicy.NONE)
                        val newTreeSha = when (treeResp) {
                            is VmResult.Success -> runCatching {
                                org.json.JSONObject(treeResp.value).getString("sha")
                            }.getOrNull()
                            is VmResult.Failure -> null
                        }

                        if (newTreeSha != null) {
                            onProgress("Creating Commit on GitHub...")
                            val newCommitBody = org.json.JSONObject().apply {
                                put("message", commitMessage)
                                put("tree", newTreeSha)
                                put("parents", org.json.JSONArray().apply { put(headSha) })
                            }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

                            val newCommitReq = Request.Builder()
                                .url("https://api.github.com/repos/$repoFullName/git/commits")
                                .post(newCommitBody)
                                .header("Authorization", "Bearer $token")
                                .header("Accept", "application/vnd.github+json")
                                .header("X-GitHub-Api-Version", "2022-11-28")
                                .build()

                            val newCommitResp = httpClient.execute(newCommitReq, RetryPolicy.NONE)
                            val newCommitSha = when (newCommitResp) {
                                is VmResult.Success -> runCatching {
                                    org.json.JSONObject(newCommitResp.value).getString("sha")
                                }.getOrNull()
                                is VmResult.Failure -> null
                            }

                            if (newCommitSha != null) {
                                onProgress("Updating $targetBranch reference...")
                                val updateRefBody = org.json.JSONObject().apply {
                                    put("sha", newCommitSha)
                                    put("force", false)
                                }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

                                val patchRefReq = Request.Builder()
                                    .url(refUrl)
                                    .patch(updateRefBody)
                                    .header("Authorization", "Bearer $token")
                                    .header("Accept", "application/vnd.github+json")
                                    .header("X-GitHub-Api-Version", "2022-11-28")
                                    .build()

                                when (val patchResp = httpClient.execute(patchRefReq, RetryPolicy.NONE)) {
                                    is VmResult.Success -> {
                                        committedSha = newCommitSha
                                    }
                                    is VmResult.Failure -> return patchResp
                                }
                            }
                        }
                    }
                }
            }

            // Fallback: File-by-file contents API
            if (committedSha == null) {
                if (changes.any { it.type == LocalFileChange.ChangeType.DELETED }) {
                    return VmResult.Failure(VmError.Network(summary = "Could not commit deletions atomically on GitHub"))
                }
                onProgress("Syncing ${changes.size} file(s) via GitHub Contents API...")
                for ((idx, change) in changes.withIndex()) {
                    onProgress("Syncing ${idx + 1}/${changes.size}: ${change.relativePath}")
                    val content = requireNotNull(change.file).readBytes()
                    val fileCommitMsg = "$commitMessage (${change.relativePath})"
                    when (val putRes = putFileContent(repoFullName, change.relativePath, content, fileCommitMsg, targetBranch)) {
                        is VmResult.Failure -> return putRes
                        is VmResult.Success -> Unit
                    }
                }
                committedSha = "contents-api"
            }

            // Update local index timestamps to match current disk state
            val updatedIndex = org.json.JSONObject()
            repoDirectory.walkTopDown().forEach { file ->
                if (file.isFile) {
                    val relPath = file.relativeTo(repoDirectory).path.replace('\\', '/')
                    if (relPath != ".github_workspace.json" && relPath != ".github_index.json" && !relPath.startsWith(".git/")) {
                        updatedIndex.put(relPath, file.lastModified())
                    }
                }
            }
            File(repoDirectory, ".github_index.json").writeText(updatedIndex.toString())

            // Update workspace marker with last sync timestamp
            wsJson.put("lastSyncedAtMillis", System.currentTimeMillis())
            wsJson.put("lastCommitSha", committedSha)
            workspaceMarker.writeText(wsJson.toString(2))

            onProgress("Sync complete!")
            VmResult.Success(
                GitHubSyncResult(
                    repoFullName = repoFullName,
                    branch = targetBranch,
                    commitSha = committedSha,
                    filesChanged = changes.size,
                    message = "Successfully committed & pushed ${changes.size} file(s) to $repoFullName ($targetBranch)",
                ),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            VmResult.Failure(
                VmError.Network(
                    summary = "Failed to sync local repository to GitHub",
                    reason = e.message,
                ),
            )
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
        const val MAX_ZIP_ENTRIES = 20_000
        const val MAX_ZIP_DECOMPRESSED_BYTES = 500L * 1024 * 1024
        const val USER_URL = "https://api.github.com/user"
        const val REPOSITORIES_URL =
            "https://api.github.com/user/repos?sort=updated&per_page=$PAGE_SIZE&affiliation=owner,collaborator,organization_member"
    }
}
