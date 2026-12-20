package digital.vmstudio.code.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubArtifact
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubConnectionDiagnostics
import digital.vmstudio.code.core.git.GitHubDeviceAuth
import digital.vmstudio.code.core.git.GitHubRepoProjectType
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitHubWorkflow
import digital.vmstudio.code.core.git.GitHubWorkflowJob
import digital.vmstudio.code.core.git.GitHubWorkflowRun
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import digital.vmstudio.code.core.update.ApkInstaller
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

typealias GitHubRepo = GitHubRepository

data class PhoneClonedProject(
    val repoFullName: String,
    val folderName: String,
    val directory: File,
    val branch: String,
    val pendingChangesCount: Int,
    val lastSyncedMillis: Long,
)

data class GitHubSettingsUiState(
    val isLoading: Boolean = false,
    val hasToken: Boolean = false,
    val username: String? = null,
    val error: String? = null,
    val repositories: List<GitHubRepo> = emptyList(),
    val deviceAuth: GitHubDeviceAuth? = null,
    val isPollingDeviceAuth: Boolean = false,
    val selectedRepo: GitHubRepo? = null,
    val workflows: List<GitHubWorkflow> = emptyList(),
    val workflowRuns: List<GitHubWorkflowRun> = emptyList(),
    val selectedRunJobs: List<GitHubWorkflowJob> = emptyList(),
    val selectedRunId: Long? = null,
    val isLoadingActions: Boolean = false,
    val actionsMessage: String? = null,
    val cloningRepoName: String? = null,
    val cloneProgressMessage: String? = null,
    val phoneProjects: List<PhoneClonedProject> = emptyList(),
    val isSyncingPhoneProject: Boolean = false,
    val phoneSyncProgressMessage: String? = null,
    val connectionDiagnostics: GitHubConnectionDiagnostics? = null,
    val isTestingConnection: Boolean = false,
    val connectionTestError: String? = null,
    val repoTypes: Map<String, GitHubRepoProjectType> = emptyMap(),
    val selectedRepoType: GitHubRepoProjectType? = null,
    val isDetectingRepoType: Boolean = false,
    val selectedBuildVariant: String = "debug",
    val selectedBranch: String = "main",
    val artifacts: List<GitHubArtifact> = emptyList(),
    val downloadingArtifactId: Long? = null,
    val artifactMessage: String? = null,
    val jobLogs: Map<Long, String> = emptyMap(),
    val loadingJobLogId: Long? = null,
)

@HiltViewModel
class GitHubSettingsViewModel @Inject constructor(
    private val github: GitHubRepositoryClient,
    private val authCoordinator: GitHubAuthCoordinator,
    private val projectRepository: ProjectRepository,
    private val apkInstaller: ApkInstaller,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GitHubSettingsUiState())
    val uiState: StateFlow<GitHubSettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            authCoordinator.state.collect { auth ->
                _uiState.update { current ->
                    current.copy(
                        hasToken = auth.isConnected,
                        username = auth.username ?: current.username,
                        deviceAuth = auth.pendingDeviceAuth,
                        isPollingDeviceAuth = auth.isAuthenticating,
                        repositories = if (auth.repositories.isNotEmpty()) auth.repositories else if (!auth.isConnected) emptyList() else current.repositories,
                        selectedRepo = if (!auth.isConnected) null else current.selectedRepo ?: auth.repositories.firstOrNull(),
                        error = auth.error?.summary ?: current.error,
                    )
                }
            }
        }
        loadRepositories()
    }

    fun selectRepository(repo: GitHubRepo) {
        _uiState.update {
            it.copy(
                selectedRepo = repo,
                selectedBranch = repo.defaultBranch,
                selectedRepoType = it.repoTypes[repo.fullName],
                selectedRunJobs = emptyList(),
                selectedRunId = null,
                artifacts = emptyList(),
                artifactMessage = null,
                jobLogs = emptyMap(),
            )
        }
        loadActionsForRepo(repo.fullName)
    }

    fun setBuildVariant(variant: String) {
        _uiState.update { it.copy(selectedBuildVariant = variant) }
    }

    fun loadActionsForRepo(repoFullName: String) {
        val repoMeta = _uiState.value.repositories.firstOrNull { it.fullName == repoFullName }
            ?: _uiState.value.selectedRepo?.takeIf { it.fullName == repoFullName }
        val branchRef = repoMeta?.defaultBranch ?: _uiState.value.selectedBranch

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingActions = true,
                    isDetectingRepoType = true,
                    actionsMessage = null,
                    selectedBranch = branchRef,
                )
            }
            coroutineScope {
                val workflowsDeferred = async { github.listWorkflows(repoFullName) }
                val runsDeferred = async { github.listWorkflowRuns(repoFullName) }
                val artifactsDeferred = async { github.listWorkflowArtifacts(repoFullName) }
                val typeDeferred = async {
                    github.detectRepositoryProjectType(
                        repoFullName = repoFullName,
                        ref = branchRef,
                        languageHint = repoMeta?.language,
                        topics = repoMeta?.topics.orEmpty(),
                    )
                }

                val workflowsResult = workflowsDeferred.await()
                val runsResult = runsDeferred.await()
                val artifactsResult = artifactsDeferred.await()
                val typeResult = typeDeferred.await()

                val failures = mutableListOf<String>()
                val workflows = when (workflowsResult) {
                    is VmResult.Success -> workflowsResult.value
                    is VmResult.Failure -> {
                        failures += workflowsResult.error.summary
                        emptyList()
                    }
                }
                val runs = when (runsResult) {
                    is VmResult.Success -> runsResult.value
                    is VmResult.Failure -> {
                        failures += runsResult.error.summary
                        emptyList()
                    }
                }
                val artifacts = when (artifactsResult) {
                    is VmResult.Success -> artifactsResult.value
                    is VmResult.Failure -> emptyList()
                }
                val detectedType = (typeResult as? VmResult.Success)?.value

                _uiState.update { current ->
                    val updatedTypes = if (detectedType != null) {
                        current.repoTypes + (repoFullName to detectedType)
                    } else {
                        current.repoTypes
                    }
                    current.copy(
                        isLoadingActions = false,
                        isDetectingRepoType = false,
                        workflows = workflows,
                        workflowRuns = runs,
                        artifacts = artifacts,
                        repoTypes = updatedTypes,
                        selectedRepoType = detectedType ?: current.selectedRepoType,
                        actionsMessage = failures.distinct().joinToString(" • ").takeIf { msg -> msg.isNotBlank() },
                    )
                }
            }
        }
    }

    fun triggerBuild(
        workflowFileName: String? = null,
        repo: String? = null,
        branch: String? = null,
        onTriggered: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val targetRepoObj = _uiState.value.selectedRepo
            ?: _uiState.value.repositories.firstOrNull()
        val targetRepo = repo ?: targetRepoObj?.fullName
        if (targetRepo.isNullOrBlank()) {
            onTriggered(false, "No repository selected. Please choose a repository first.")
            return
        }
        val effectiveBranch = branch ?: targetRepoObj?.defaultBranch ?: _uiState.value.selectedBranch
        val effectiveWorkflow = workflowFileName?.takeIf { it.isNotBlank() } ?: run {
            val activePaths = _uiState.value.workflows
                .filter { it.state.equals("active", ignoreCase = true) }
                .map { it.path.substringAfterLast('/') }
            activePaths.firstOrNull { it.equals("build.yml", ignoreCase = true) }
                ?: activePaths.firstOrNull { it.equals("android.yml", ignoreCase = true) }
                ?: activePaths.firstOrNull { it.equals("wp-plugin-ci.yml", ignoreCase = true) }
                ?: activePaths.firstOrNull { !it.contains("maintenance", ignoreCase = true) }
                ?: "build.yml"
        }

        val inputs = if (_uiState.value.selectedRepoType == GitHubRepoProjectType.ANDROID_APP &&
            (effectiveWorkflow.equals("android.yml", ignoreCase = true) || effectiveWorkflow.equals("build.yml", ignoreCase = true))
        ) {
            mapOf("variant" to _uiState.value.selectedBuildVariant)
        } else {
            emptyMap()
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                var result = github.dispatchWorkflow(targetRepo, effectiveWorkflow, effectiveBranch, inputs)
                // Fallback without inputs if the repo's existing workflow doesn't declare a `variant` input
                if (result is VmResult.Failure && inputs.isNotEmpty()) {
                    result = github.dispatchWorkflow(targetRepo, effectiveWorkflow, effectiveBranch, emptyMap())
                }
                when (result) {
                    is VmResult.Success -> {
                        _uiState.update { it.copy(isLoading = false) }
                        onTriggered(true, "Cloud build '$effectiveWorkflow' dispatched to $targetRepo ($effectiveBranch)!")
                        delay(2500)
                        loadActionsForRepo(targetRepo)
                    }
                    is VmResult.Failure -> {
                        val message = result.error.summary
                        _uiState.update { it.copy(isLoading = false, error = message) }
                        onTriggered(false, message)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                val message = exception.message ?: "Failed to trigger GitHub workflow"
                _uiState.update { it.copy(isLoading = false, error = message) }
                onTriggered(false, message)
            }
        }
    }

    fun inspectRun(repoFullName: String, runId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true, selectedRunId = runId) }
            when (val result = github.getWorkflowRunJobs(repoFullName, runId)) {
                is VmResult.Success -> {
                    _uiState.update { it.copy(isLoadingActions = false, selectedRunJobs = result.value) }
                }
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isLoadingActions = false, actionsMessage = result.error.summary) }
                }
            }
        }
    }

    fun createDefaultAndroidWorkflow(repoFullName: String, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        val branch = _uiState.value.selectedRepo?.takeIf { it.fullName == repoFullName }?.defaultBranch ?: "main"
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            when (val result = github.createDefaultAndroidWorkflow(repoFullName, branch)) {
                is VmResult.Success -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(true, "Added .github/workflows/android.yml pipeline to $repoFullName!")
                    loadActionsForRepo(repoFullName)
                }
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(false, "Failed to create workflow: ${result.error.summary}")
                }
            }
        }
    }

    fun createWordPressPluginWorkflow(repoFullName: String, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        val branch = _uiState.value.selectedRepo?.takeIf { it.fullName == repoFullName }?.defaultBranch ?: "main"
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            when (val result = github.createWordPressPluginWorkflow(repoFullName, branch)) {
                is VmResult.Success -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(true, "Added .github/workflows/wp-plugin-ci.yml to $repoFullName!")
                    loadActionsForRepo(repoFullName)
                }
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(false, "Failed to create WP plugin workflow: ${result.error.summary}")
                }
            }
        }
    }

    fun loadJobLogs(repoFullName: String, jobId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(loadingJobLogId = jobId) }
            when (val result = github.getWorkflowJobLogs(repoFullName, jobId)) {
                is VmResult.Success -> {
                    _uiState.update { current ->
                        current.copy(
                            loadingJobLogId = null,
                            jobLogs = current.jobLogs + (jobId to result.value),
                        )
                    }
                }
                is VmResult.Failure -> {
                    _uiState.update { current ->
                        current.copy(
                            loadingJobLogId = null,
                            jobLogs = current.jobLogs + (jobId to "Failed to load logs: ${result.error.summary}"),
                        )
                    }
                }
            }
        }
    }

    fun downloadAndInstallArtifact(
        context: Context,
        artifact: GitHubArtifact,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    downloadingArtifactId = artifact.id,
                    artifactMessage = "Downloading ${artifact.name}...",
                )
            }
            val downloadsDir = File(context.cacheDir, "downloads").apply { mkdirs() }
            val safeName = artifact.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val zipFile = File(downloadsDir, "${safeName}_${artifact.id}.zip")

            when (val dl = github.downloadArtifactZip(artifact.archiveDownloadUrl, zipFile)) {
                is VmResult.Failure -> {
                    val msg = "Download failed: ${dl.error.summary}"
                    _uiState.update { it.copy(downloadingArtifactId = null, artifactMessage = msg) }
                    onResult(false, msg)
                    return@launch
                }
                is VmResult.Success -> {
                    val apkResult = github.extractApkFromArtifactZip(zipFile, downloadsDir)
                    if (apkResult is VmResult.Success) {
                        val apkFile = apkResult.value
                        val installRes = apkInstaller.install(apkFile)
                        _uiState.update {
                            it.copy(
                                downloadingArtifactId = null,
                                artifactMessage = "Ready: ${apkFile.name}",
                            )
                        }
                        when (installRes) {
                            is VmResult.Success -> onResult(true, "Opening Android installer for ${apkFile.name}...")
                            is VmResult.Failure -> onResult(false, installRes.error.summary)
                        }
                    } else {
                        // Non-APK artifact (e.g. WordPress plugin ZIP)
                        _uiState.update {
                            it.copy(
                                downloadingArtifactId = null,
                                artifactMessage = "Saved archive: ${zipFile.name} (${zipFile.length() / 1024} KB)",
                            )
                        }
                        onResult(true, "Saved ${zipFile.name} to app cache/downloads/")
                    }
                }
            }
        }
    }

    fun rerunWorkflowRun(repoFullName: String, runId: Long, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            when (val result = github.rerunWorkflowRun(repoFullName, runId)) {
                is VmResult.Success -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(true, "Re-run initiated for run #$runId")
                    delay(2000)
                    loadActionsForRepo(repoFullName)
                }
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(false, result.error.summary)
                }
            }
        }
    }

    fun cancelWorkflowRun(repoFullName: String, runId: Long, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            when (val result = github.cancelWorkflowRun(repoFullName, runId)) {
                is VmResult.Success -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(true, "Cancelled run #$runId")
                    delay(2000)
                    loadActionsForRepo(repoFullName)
                }
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isLoadingActions = false) }
                    onResult(false, result.error.summary)
                }
            }
        }
    }

    fun connectOneClick(context: Context) {
        _uiState.update { it.copy(error = null) }
        authCoordinator.startOneClickSignIn(
            openUrl = { url ->
                openOAuthBrowser(context, url) { err ->
                    _uiState.update { it.copy(error = err) }
                }
            },
            onSignedIn = {
                loadRepositories()
            },
        )
    }

    fun cancelDeviceAuth() {
        authCoordinator.cancelSignIn()
    }

    fun testConnection() {
        viewModelScope.launch {
            _uiState.update { it.copy(isTestingConnection = true, connectionTestError = null, connectionDiagnostics = null) }
            try {
                val diagnostics = authCoordinator.testGitHubConnection(bypassOfflineCheck = true)
                _uiState.update { it.copy(isTestingConnection = false, connectionDiagnostics = diagnostics) }
                if (!diagnostics.allOk) {
                    val first = diagnostics.firstFailure
                    val summary = (first?.result as? digital.vmstudio.code.core.git.GitHubConnectionResult.Failed)?.summary ?: "Check failed"
                    _uiState.update { it.copy(connectionTestError = first?.let { "Connection failed at ${it.name}: $summary" } ?: "Connection test failed") }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                _uiState.update { it.copy(isTestingConnection = false, connectionTestError = e.message ?: "Connection test failed") }
            }
        }
    }

    fun signOut(onCleared: () -> Unit = {}) {
        _uiState.update {
            it.copy(
                hasToken = false,
                username = null,
                repositories = emptyList(),
                selectedRepo = null,
                workflows = emptyList(),
                workflowRuns = emptyList(),
                selectedRunJobs = emptyList(),
                selectedRunId = null,
                error = null,
            )
        }
        authCoordinator.signOut(onCleared)
    }

    fun loadRepositories() {
        viewModelScope.launch {
            val tokenExists = github.hasToken()
            if (!tokenExists) {
                _uiState.update { it.copy(isLoading = false, hasToken = false, username = null, repositories = emptyList(), error = null) }
                return@launch
            }
            _uiState.update { it.copy(isLoading = true, hasToken = true, error = null) }
            try {
                when (val result = authCoordinator.refreshRepositories(forceRefresh = true)) {
                    is VmResult.Success -> {
                        val repos = result.value
                        val initialSelected = repos.firstOrNull()
                        _uiState.update {
                            it.copy(
                                repositories = repos,
                                selectedRepo = it.selectedRepo ?: initialSelected,
                                hasToken = true,
                                isLoading = false,
                            )
                        }
                        if (initialSelected != null && _uiState.value.workflows.isEmpty()) {
                            loadActionsForRepo(initialSelected.fullName)
                        }
                    }
                    is VmResult.Failure -> _uiState.update {
                        it.copy(isLoading = false, hasToken = true, error = result.error.summary)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, error = exception.message ?: "Could not load GitHub repositories")
                }
            }
        }
    }

    /**
     * Clones a repository archive into internal phone storage and registers it
     * as a first-class local project for instant offline AI and editing.
     */
    fun cloneToPhone(
        repo: GitHubRepo,
        context: Context,
        onComplete: (Boolean, String) -> Unit,
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    cloningRepoName = repo.fullName,
                    cloneProgressMessage = "Preparing phone storage...",
                )
            }
            try {
                val base = context.getExternalFilesDir(null) ?: context.filesDir
                val projectsDir = File(base, "projects")
                val repoFolderName = repo.fullName.substringAfter("/").ifBlank { "repo" }
                val destDir = File(projectsDir, repoFolderName)

                val result = github.cloneRepositoryToPhone(
                    repoFullName = repo.fullName,
                    destinationDirectory = destDir,
                    ref = repo.defaultBranch,
                    onProgress = { progress ->
                        _uiState.update { it.copy(cloneProgressMessage = progress) }
                    },
                )

                when (result) {
                    is VmResult.Failure -> {
                        _uiState.update { it.copy(cloningRepoName = null, cloneProgressMessage = null) }
                        onComplete(false, result.error.summary)
                    }
                    is VmResult.Success -> {
                        val created = projectRepository.create(
                            name = repo.fullName.substringAfter("/"),
                            serverId = "local",
                            remotePath = destDir.absolutePath,
                            description = repo.description ?: "GitHub: ${repo.fullName}",
                            branch = repo.defaultBranch,
                        )
                        _uiState.update { it.copy(cloningRepoName = null, cloneProgressMessage = null) }
                        when (created) {
                            is VmResult.Failure -> onComplete(false, "Downloaded files, but failed to register project: ${created.error.summary}")
                            is VmResult.Success -> {
                                loadPhoneProjects(context)
                                onComplete(true, "Cloned to phone memory! Available under Projects → Local.")
                            }
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                _uiState.update { it.copy(cloningRepoName = null, cloneProgressMessage = null) }
                onComplete(false, e.message ?: "Failed to clone repository")
            }
        }
    }

    /**
     * Scans phone storage for cloned GitHub repositories and calculates pending changes.
     */
    fun loadPhoneProjects(context: Context) {
        viewModelScope.launch {
            try {
                val base = context.getExternalFilesDir(null) ?: context.filesDir
                val projectsDir = File(base, "projects")
                val dirs = github.listClonedRepositories(projectsDir)
                val projects = dirs.mapNotNull { dir ->
                    val marker = File(dir, ".github_workspace.json")
                    if (!marker.exists()) return@mapNotNull null
                    runCatching {
                        val json = org.json.JSONObject(marker.readText())
                        val changes = github.scanLocalChanges(dir)
                        PhoneClonedProject(
                            repoFullName = json.optString("repoFullName", dir.name),
                            folderName = dir.name,
                            directory = dir,
                            branch = json.optString("branch", "main"),
                            pendingChangesCount = changes.size,
                            lastSyncedMillis = json.optLong("lastSyncedAtMillis", json.optLong("clonedAtMillis", 0L)),
                        )
                    }.getOrNull()
                }
                _uiState.update { it.copy(phoneProjects = projects) }
            } catch (e: Exception) {
                // Non-critical scan failure
            }
        }
    }

    /**
     * Commits and pushes pending local changes from phone memory directly to GitHub.
     */
    fun syncPhoneProject(
        project: PhoneClonedProject,
        commitMessage: String,
        context: Context,
        onComplete: (Boolean, String) -> Unit,
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSyncingPhoneProject = true,
                    phoneSyncProgressMessage = "Scanning changes...",
                )
            }
            try {
                val result = github.syncPhoneRepositoryToGitHub(
                    repoDirectory = project.directory,
                    commitMessage = commitMessage.ifBlank { "Update files from X-Codes phone memory" },
                    branch = project.branch,
                    onProgress = { msg ->
                        _uiState.update { it.copy(phoneSyncProgressMessage = msg) }
                    },
                )
                _uiState.update { it.copy(isSyncingPhoneProject = false, phoneSyncProgressMessage = null) }
                when (result) {
                    is VmResult.Failure -> onComplete(false, result.error.summary)
                    is VmResult.Success -> {
                        loadPhoneProjects(context)
                        onComplete(true, result.value.message)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                _uiState.update { it.copy(isSyncingPhoneProject = false, phoneSyncProgressMessage = null) }
                onComplete(false, e.message ?: "Sync failed")
            }
        }
    }
}
