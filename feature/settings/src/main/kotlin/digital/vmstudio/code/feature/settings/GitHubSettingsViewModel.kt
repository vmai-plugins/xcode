package digital.vmstudio.code.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.AndroidProjectKind
import digital.vmstudio.code.core.git.androidProjectKind
import digital.vmstudio.code.core.git.isApkWorkflow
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

typealias GitHubRepo = GitHubRepository

data class PhoneClonedProject(
    val repoFullName: String,
    val folderName: String,
    val directory: File,
    val branch: String,
    val changes: List<digital.vmstudio.code.core.git.LocalFileChange>,
    val lastSyncedMillis: Long,
) {
    val pendingChangesCount: Int get() = changes.size
}

data class GitHubSettingsUiState(
    val isLoading: Boolean = false,
    val hasToken: Boolean = false,
    val username: String? = null,
    val error: String? = null,
    val repositories: List<GitHubRepo> = emptyList(),
    val deviceAuth: GitHubDeviceAuth? = null,
    val isPollingDeviceAuth: Boolean = false,
    val selectedRepo: GitHubRepo? = null,
    val androidKind: AndroidProjectKind? = null,
    val apkWorkflows: Set<String> = emptySet(),
    val signingReferences: Set<String> = emptySet(),
    val workflows: List<GitHubWorkflow> = emptyList(),
    val dispatchableWorkflows: Set<String> = emptySet(),
    val repositoriesIncomplete: Boolean = false,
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
    private var actionsLoad: kotlinx.coroutines.Job? = null
    private var inspectedRunLoad: kotlinx.coroutines.Job? = null

    init {
        viewModelScope.launch {
            authCoordinator.state.collect { auth ->
                val previous = _uiState.value.selectedRepo
                val repos = if (auth.isConnected) auth.repositories else emptyList()
                val selected = repos.firstOrNull { it.id == previous?.id } ?: repos.firstOrNull()
                val targetChanged = previous?.fullName != selected?.fullName ||
                    previous?.defaultBranch != selected?.defaultBranch
                if (targetChanged) {
                    actionsLoad?.cancel()
                    inspectedRunLoad?.cancel()
                }
                _uiState.update { current ->
                    val updated = current.copy(
                        hasToken = auth.isConnected,
                        username = auth.username,
                        deviceAuth = auth.pendingDeviceAuth,
                        isPollingDeviceAuth = auth.isAuthenticating,
                        repositories = repos,
                        selectedRepo = selected,
                        error = auth.error?.summary ?: current.error,
                        repositoriesIncomplete = auth.isConnected && auth.repositoriesIncomplete,
                    )
                    if (targetChanged) updated.copy(
                        workflows = emptyList(),
                        dispatchableWorkflows = emptySet(),
                        workflowRuns = emptyList(),
                        selectedRunJobs = emptyList(),
                        selectedRunId = null,
                        androidKind = null,
                        apkWorkflows = emptySet(),
                        signingReferences = emptySet(),
                        isLoadingActions = false,
                        actionsMessage = null,
                    ) else updated
                }
                if (targetChanged && selected != null) loadActionsForRepo(selected.fullName)
            }
        }
        loadRepositories()
    }

    fun selectRepository(repo: GitHubRepo) {
        inspectedRunLoad?.cancel()
        _uiState.update {
            it.copy(
                selectedRepo = repo,
                selectedRunJobs = emptyList(),
                selectedRunId = null,
                workflows = emptyList(),
                dispatchableWorkflows = emptySet(),
                workflowRuns = emptyList(),
                androidKind = null,
                apkWorkflows = emptySet(),
                signingReferences = emptySet(),
            )
        }
        loadActionsForRepo(repo.fullName)
    }

    fun loadActionsForRepo(repoFullName: String) {
        if (_uiState.value.selectedRepo?.fullName != repoFullName) return
        actionsLoad?.cancel()
        actionsLoad = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true, actionsMessage = null) }
            val workflowsResult = github.listWorkflows(repoFullName)
            val runsResult = github.listWorkflowRuns(repoFullName)
            val repo = _uiState.value.repositories.firstOrNull { it.fullName == repoFullName }
            val treeResult = github.getRepositoryTree(repoFullName, repo?.defaultBranch?.ifBlank { "main" } ?: "main")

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
            val kind = when (treeResult) {
                is VmResult.Failure -> {
                    failures += treeResult.error.summary
                    null
                }
                is VmResult.Success -> androidProjectKind(treeResult.value.filter { it.type == "blob" }.map { it.path })
            }

            val sources = coroutineScope {
                workflows.filter { it.state.equals("active", ignoreCase = true) }.chunked(4).flatMap { batch ->
                    batch.map { workflow ->
                        async {
                            workflow.path to github.getFileContent(repoFullName, workflow.path, repo?.defaultBranch?.ifBlank { null })
                        }
                    }.awaitAll()
                }
            }
            val dispatchable = mutableSetOf<String>()
            val apkWorkflows = mutableSetOf<String>()
            val signing = mutableSetOf<String>()
            for ((path, file) in sources) {
                when (file) {
                    is VmResult.Failure -> failures += file.error.summary
                    is VmResult.Success -> {
                        signing += digital.vmstudio.code.core.git.signingReferences(file.value)
                        if (digital.vmstudio.code.core.git.canDispatchWithoutInputs(file.value)) dispatchable += path
                        if (isApkWorkflow(file.value)) apkWorkflows += path
                    }
                }
            }

            _uiState.update {
                if (it.selectedRepo?.fullName != repoFullName) return@update it
                it.copy(
                    isLoadingActions = false,
                    workflows = workflows,
                    dispatchableWorkflows = dispatchable,
                    workflowRuns = runs,
                    androidKind = kind,
                    apkWorkflows = apkWorkflows,
                    signingReferences = signing,
                    actionsMessage = failures.distinct().joinToString(" • ").takeIf { msg -> msg.isNotBlank() },
                )
            }
        }
    }

    fun triggerBuild(
        workflowFileName: String? = null,
        repo: String? = null,
        branch: String? = null,
        onTriggered: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val targetRepo = repo ?: _uiState.value.selectedRepo?.fullName ?: _uiState.value.repositories.firstOrNull()?.fullName
        if (targetRepo.isNullOrBlank()) {
            onTriggered(false, "No repository selected. Please choose a repository first.")
            return
        }
        val current = _uiState.value
        val verifiedNames = current.dispatchableWorkflows.map { it.substringAfterLast('/') }
        val effectiveWorkflow = workflowFileName ?: current.apkWorkflows.singleOrNull()?.substringAfterLast('/')
        if (current.selectedRepo?.fullName != targetRepo || effectiveWorkflow == null || effectiveWorkflow !in verifiedNames) {
            onTriggered(false, "Refresh this repository and select a workflow verified for manual runs.")
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                val targetBranch = branch?.takeIf { it.isNotBlank() }
                    ?: _uiState.value.repositories.firstOrNull { it.fullName == targetRepo }?.defaultBranch
                    ?: "main"
                when (val result = github.dispatchWorkflow(targetRepo, effectiveWorkflow, targetBranch)) {
                    is VmResult.Success -> {
                        _uiState.update { it.copy(isLoading = false) }
                        onTriggered(true, "Cloud build '$effectiveWorkflow' dispatched to $targetRepo! Checking runs...")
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

    suspend fun watchRuns(repo: GitHubRepo) {
        while (_uiState.value.selectedRepo?.id == repo.id) {
            delay(20_000)
            if (_uiState.value.isLoadingActions) continue
            val result = github.listWorkflowRuns(repo.fullName)
            if (result is VmResult.Success) {
                _uiState.update {
                    if (it.selectedRepo?.id == repo.id && !it.isLoadingActions) it.copy(workflowRuns = result.value) else it
                }
            }
        }
    }

    fun inspectRun(repoFullName: String, runId: Long) {
        if (_uiState.value.selectedRepo?.fullName != repoFullName) return
        inspectedRunLoad?.cancel()
        _uiState.update { it.copy(selectedRunId = runId, selectedRunJobs = emptyList()) }
        inspectedRunLoad = viewModelScope.launch {
            when (val result = github.getWorkflowRunJobs(repoFullName, runId)) {
                is VmResult.Success -> {
                    _uiState.update { if (it.selectedRepo?.fullName == repoFullName && it.selectedRunId == runId) it.copy(selectedRunJobs = result.value) else it }
                }
                is VmResult.Failure -> {
                    _uiState.update {
                        if (it.selectedRepo?.fullName == repoFullName && it.selectedRunId == runId) {
                            it.copy(actionsMessage = result.error.summary)
                        } else it
                    }
                }
            }
        }
    }

    fun clearInspectedRun() {
        inspectedRunLoad?.cancel()
        _uiState.update { it.copy(selectedRunId = null, selectedRunJobs = emptyList()) }
    }

    fun createDefaultAndroidWorkflow(repoFullName: String, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            val repo = _uiState.value.repositories.firstOrNull { it.fullName == repoFullName }
            val branch = repo?.defaultBranch?.ifBlank { "main" } ?: "main"
            val tree = github.getRepositoryTree(repoFullName, branch)
            val kind = (tree as? VmResult.Success)?.value?.let { files ->
                androidProjectKind(files.filter { it.type == "blob" }.map { it.path })
            }
            if (kind != AndroidProjectKind.ROOT_GRADLE) {
                val reason = (tree as? VmResult.Failure)?.error?.summary
                    ?: "The default Gradle template needs a root wrapper. Flutter apps need a Flutter workflow."
                _uiState.update { it.copy(isLoadingActions = false, actionsMessage = reason) }
                onResult(false, reason)
                return@launch
            }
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
                dispatchableWorkflows = emptySet(),
                androidKind = null,
                apkWorkflows = emptySet(),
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
                    is VmResult.Success -> _uiState.update { it.copy(isLoading = false) }
                    is VmResult.Failure -> _uiState.update {
                        it.copy(isLoading = false, error = result.error.summary)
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
                val repoFolderName = repo.fullName.replace('/', '@')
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
        val projectsDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "projects")
        viewModelScope.launch {
            try {
                val projects = withContext(Dispatchers.IO) {
                    github.listClonedRepositories(projectsDir).mapNotNull { dir ->
                        runCatching {
                            val marker = File(dir, ".github_workspace.json")
                            val json = org.json.JSONObject(marker.readText())
                            PhoneClonedProject(
                                repoFullName = json.getString("repoFullName"),
                                folderName = dir.name,
                                directory = dir,
                                branch = json.optString("branch", "main"),
                                changes = github.scanLocalChanges(dir),
                                lastSyncedMillis = json.optLong("lastSyncedAtMillis", json.optLong("clonedAtMillis", 0L)),
                            )
                        }.getOrNull()
                    }
                }
                _uiState.update { it.copy(phoneProjects = projects) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(error = error.message ?: "Could not scan phone projects") }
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
                    reviewedChanges = project.changes,
                    reviewedRepo = project.repoFullName,
                    onProgress = { msg ->
                        _uiState.update { it.copy(phoneSyncProgressMessage = msg) }
                    },
                )
                _uiState.update { it.copy(isSyncingPhoneProject = false, phoneSyncProgressMessage = null) }
                loadPhoneProjects(context)
                when (result) {
                    is VmResult.Failure -> onComplete(false, result.error.summary)
                    is VmResult.Success -> {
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
