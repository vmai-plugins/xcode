package digital.vmstudio.code.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubArtifact
import digital.vmstudio.code.core.update.ApkInstaller
import digital.vmstudio.code.core.git.GitHubConnectionDiagnostics
import digital.vmstudio.code.core.git.GitHubDeviceAuth
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitHubWorkflow
import digital.vmstudio.code.core.git.GitHubWorkflowJob
import digital.vmstudio.code.core.git.GitHubWorkflowRun
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
    internal val repositoryBuildKind: RepositoryBuildKind? = null,
    val apkWorkflow: GitHubWorkflow? = null,
    val buildBranch: String? = null,
    val branches: List<String> = emptyList(),
    val branchError: String? = null,
    val isLoadingBranches: Boolean = false,
    val variantInput: ApkBuildVariantInput? = null,
    val variant: String? = null,
    val canCreateAndroidWorkflow: Boolean = false,
    val isDispatchingBuild: Boolean = false,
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
)

data class BuildArtifactState(
    val repo: String,
    val runId: Long,
    val loading: Boolean = false,
    val artifacts: List<GitHubArtifact> = emptyList(),
    val apks: List<GitHubDownloadedApk> = emptyList(),
    val error: String? = null,
)

@HiltViewModel
class GitHubSettingsViewModel @Inject constructor(
    private val github: GitHubRepositoryClient,
    private val authCoordinator: GitHubAuthCoordinator,
    private val projectRepository: ProjectRepository,
    private val apkDownloads: GitHubApkDownloads,
    private val apkInstaller: ApkInstaller,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GitHubSettingsUiState())
    val uiState: StateFlow<GitHubSettingsUiState> = _uiState.asStateFlow()

    private var actionsJob: Job? = null
    private var branchesJob: Job? = null
    private var artifactsJob: Job? = null
    private val _artifactState = MutableStateFlow<BuildArtifactState?>(null)
    val artifactState = _artifactState.asStateFlow()
    private var runDetailsJob: Job? = null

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
        branchesJob?.cancel()
        closeArtifacts()
        runDetailsJob?.cancel()
        _uiState.update {
            it.copy(
                selectedRepo = repo,
                buildBranch = null,
                branches = emptyList(),
                branchError = null,
                isLoadingBranches = false,
                variantInput = null,
                variant = null,
                selectedRunJobs = emptyList(),
                selectedRunId = null,
                workflows = emptyList(),
                workflowRuns = emptyList(),
                repositoryBuildKind = null,
                apkWorkflow = null,
                canCreateAndroidWorkflow = false,
            )
        }
        loadActionsForRepo(repo.fullName)
    }

    fun loadBuildBranches() {
        val repo = _uiState.value.selectedRepo ?: return
        if (_uiState.value.isLoadingBranches) return
        branchesJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingBranches = true, branchError = null) }
            val result = github.listBranches(repo.fullName)
            if (_uiState.value.selectedRepo?.fullName != repo.fullName) return@launch
            _uiState.update { state ->
                when (result) {
                    is VmResult.Success -> state.copy(
                        isLoadingBranches = false,
                        branches = (listOf(repo.defaultBranch) + result.value).distinct(),
                    )
                    is VmResult.Failure -> state.copy(isLoadingBranches = false, branchError = result.error.summary)
                }
            }
        }
    }

    fun selectBuildBranch(branch: String) {
        val state = _uiState.value
        val repo = state.selectedRepo ?: return
        if (branch != repo.defaultBranch && branch !in state.branches) return
        if (branch == (state.buildBranch ?: repo.defaultBranch)) return
        closeArtifacts()
        _uiState.update {
            it.copy(buildBranch = branch, apkWorkflow = null, repositoryBuildKind = null, variantInput = null, variant = null)
        }
        loadActionsForRepo(repo.fullName)
    }

    fun selectBuildVariant(variant: String) {
        _uiState.update { if (variant in it.variantInput?.choices.orEmpty()) it.copy(variant = variant) else it }
    }

    fun openArtifacts(repo: String, runId: Long) {
        if (_uiState.value.selectedRepo?.fullName != repo) return
        closeArtifacts()
        _artifactState.value = BuildArtifactState(repo, runId, loading = true)
        artifactsJob = viewModelScope.launch {
            val result = github.listWorkflowArtifacts(repo, runId)
            _artifactState.value = when (result) {
                is VmResult.Success -> BuildArtifactState(repo, runId, artifacts = result.value)
                is VmResult.Failure -> BuildArtifactState(repo, runId, error = result.error.summary)
            }
        }
    }

    fun downloadArtifact(artifact: GitHubArtifact) {
        val state = _artifactState.value ?: return
        if (state.loading || artifact !in state.artifacts) return
        _artifactState.value = state.copy(loading = true, error = null)
        artifactsJob = viewModelScope.launch {
            val result = apkDownloads.download(state.repo, artifact.id)
            state.apks.forEach { it.file.delete() }
            _artifactState.value = when (result) {
                is VmResult.Success -> state.copy(loading = false, apks = result.value)
                is VmResult.Failure -> state.copy(loading = false, apks = emptyList(), error = result.error.summary)
            }
        }
    }

    fun installArtifact(apk: GitHubDownloadedApk) {
        if (apk !in _artifactState.value?.apks.orEmpty() || apk.details.signerSha256.isEmpty()) return
        val result = apkInstaller.install(apk.file)
        if (result is VmResult.Failure) {
            _artifactState.value = _artifactState.value?.copy(error = result.error.summary)
        }
    }

    fun closeArtifacts() {
        artifactsJob?.cancel()
        // Leave an APK already handed to PackageInstaller in cache for Android to read.
        _artifactState.value = null
    }

    fun loadActionsForRepo(repoFullName: String) {
        val repo = _uiState.value.selectedRepo?.takeIf { it.fullName == repoFullName } ?: return
        actionsJob?.cancel()
        actionsJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true, actionsMessage = null) }
            val branch = _uiState.value.buildBranch ?: repo.defaultBranch
            val workflowsRequest = async { github.listWorkflows(repoFullName) }
            val runsRequest = async { github.listWorkflowRuns(repoFullName) }
            val treeRequest = async { github.getRepositoryTree(repoFullName, branch) }
            val workflowsResult = workflowsRequest.await()
            val runsResult = runsRequest.await()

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

            val tree = treeRequest.await()
            val paths = (tree as? VmResult.Success)?.value.orEmpty()
                .filter { it.type == "blob" }.map { it.path }.toSet()
            if (tree is VmResult.Failure) failures += tree.error.summary
            suspend fun readFile(path: String) =
                (github.getFileContent(repoFullName, path, branch) as? VmResult.Success)?.value
            val gradleScripts = paths.filter { it.substringAfterLast('/') in setOf("build.gradle", "build.gradle.kts") }
                .sortedWith(compareBy<String> { path -> if (path.startsWith("app/")) 0 else 1 }.thenBy { it.length })
                .take(12).mapNotNull { readFile(it) }
            val phpHeaders = if (gradleScripts.isEmpty()) {
                paths.filter { '/' !in it && it.endsWith(".php", ignoreCase = true) }.sorted().take(8)
                    .mapNotNull { readFile(it)?.take(8_192) }
            } else {
                emptyList()
            }
            val kind = if (tree is VmResult.Failure) RepositoryBuildKind.UNKNOWN
                else repositoryBuildKind(paths, gradleScripts, phpHeaders)
            var apkWorkflow: GitHubWorkflow? = null
            var variantInput: ApkBuildVariantInput? = null
            if (kind == RepositoryBuildKind.ANDROID_APP) {
                for (workflow in workflows.filter { it.state == "active" }.take(12)) {
                    val source = readFile(workflow.path) ?: continue
                    if (!supportsManualApkBuild(source)) continue
                    if (branch != repo.defaultBranch) {
                        val mainSource = (github.getFileContent(repoFullName, workflow.path, repo.defaultBranch) as? VmResult.Success)?.value
                        if (mainSource?.let(::supportsManualApkBuild) != true) continue
                    }
                    variantInput = apkBuildVariantInput(source)
                    apkWorkflow = workflow
                    break
                }
            }
            if (_uiState.value.selectedRepo?.fullName != repoFullName) return@launch

            _uiState.update {
                it.copy(
                    isLoadingActions = false,
                    workflows = workflows,
                    repositoryBuildKind = kind,
                    apkWorkflow = apkWorkflow,
                    variantInput = variantInput,
                    variant = it.variant?.takeIf { value -> value in variantInput?.choices.orEmpty() }
                        ?: variantInput?.defaultValue ?: variantInput?.choices?.firstOrNull(),
                    canCreateAndroidWorkflow = kind == RepositoryBuildKind.ANDROID_APP && "gradlew" in paths && ".github/workflows/android.yml" !in paths && branch == repo.defaultBranch,
                    workflowRuns = runs,
                    actionsMessage = failures.distinct().joinToString(" • ").takeIf { msg -> msg.isNotBlank() },
                )
            }
        }
    }

    fun triggerBuild(onTriggered: (Boolean, String) -> Unit) {
        val state = _uiState.value
        val repo = state.selectedRepo ?: return
        val workflow = state.apkWorkflow ?: return
        if (state.isDispatchingBuild || state.isLoadingActions || !state.hasToken) return

        val branch = state.buildBranch ?: repo.defaultBranch
        val inputs = if (state.variantInput != null && state.variant != null) mapOf(state.variantInput.key to state.variant)
            else emptyMap()
        _uiState.update { it.copy(isDispatchingBuild = true) }
        viewModelScope.launch {
            try {
                when (val result = github.dispatchWorkflow(repo.fullName, workflow.id.toString(), branch, inputs, exactTarget = true)) {
                    is VmResult.Success -> {
                        onTriggered(true, "Build requested on $branch.")
                        delay(2_500)
                        loadActionsForRepo(repo.fullName)
                    }
                    is VmResult.Failure -> onTriggered(false, result.error.reason ?: result.error.summary)
                }
            } finally {
                _uiState.update { it.copy(isDispatchingBuild = false) }
            }
        }
    }

    fun inspectRun(repoFullName: String, runId: Long) {
        if (_uiState.value.selectedRepo?.fullName != repoFullName) return
        runDetailsJob?.cancel()
        runDetailsJob = viewModelScope.launch {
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
        val state = _uiState.value
        if (state.selectedRepo?.fullName != repoFullName || !state.canCreateAndroidWorkflow || state.isLoadingActions) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            when (val result = github.createDefaultAndroidWorkflow(repoFullName, state.selectedRepo.defaultBranch)) {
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
        actionsJob?.cancel()
        branchesJob?.cancel()
        runDetailsJob?.cancel()
        closeArtifacts()
        _uiState.update {
            it.copy(
                hasToken = false,
                username = null,
                repositories = emptyList(),
                selectedRepo = null,
                buildBranch = null,
                branches = emptyList(),
                branchError = null,
                isLoadingBranches = false,
                apkWorkflow = null,
                variantInput = null,
                variant = null,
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
                        if (_uiState.value.workflows.isEmpty()) {
                            _uiState.value.selectedRepo?.fullName?.let(::loadActionsForRepo)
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
