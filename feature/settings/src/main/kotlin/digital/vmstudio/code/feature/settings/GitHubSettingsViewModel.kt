package digital.vmstudio.code.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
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

@HiltViewModel
class GitHubSettingsViewModel @Inject constructor(
    private val github: GitHubRepositoryClient,
    private val authCoordinator: GitHubAuthCoordinator,
    private val projectRepository: ProjectRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GitHubSettingsUiState())
    val uiState: StateFlow<GitHubSettingsUiState> = _uiState.asStateFlow()

    private var actionsJob: Job? = null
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
        runDetailsJob?.cancel()
        _uiState.update {
            it.copy(
                selectedRepo = repo,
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

    fun loadActionsForRepo(repoFullName: String) {
        val repo = _uiState.value.selectedRepo?.takeIf { it.fullName == repoFullName } ?: return
        actionsJob?.cancel()
        actionsJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true, actionsMessage = null) }
            val branch = repo.defaultBranch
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
            if (kind == RepositoryBuildKind.ANDROID_APP) {
                for (workflow in workflows.filter { it.state == "active" }.take(12)) {
                    if (readFile(workflow.path)?.let(::supportsManualApkBuild) == true) {
                        apkWorkflow = workflow
                        break
                    }
                }
            }
            if (_uiState.value.selectedRepo?.fullName != repoFullName) return@launch

            _uiState.update {
                it.copy(
                    isLoadingActions = false,
                    workflows = workflows,
                    repositoryBuildKind = kind,
                    apkWorkflow = apkWorkflow,
                    canCreateAndroidWorkflow = kind == RepositoryBuildKind.ANDROID_APP && "gradlew" in paths && ".github/workflows/android.yml" !in paths,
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

        _uiState.update { it.copy(isDispatchingBuild = true) }
        viewModelScope.launch {
            try {
                when (val result = github.dispatchWorkflow(repo.fullName, workflow.path.substringAfterLast('/'), repo.defaultBranch)) {
                    is VmResult.Success -> {
                        onTriggered(true, "Build requested on ${repo.defaultBranch}.")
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
