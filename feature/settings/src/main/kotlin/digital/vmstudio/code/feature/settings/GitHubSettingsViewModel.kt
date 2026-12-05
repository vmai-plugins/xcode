package digital.vmstudio.code.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubDeviceAuth
import digital.vmstudio.code.core.git.GitHubDevicePollResult
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.git.GitHubWorkflow
import digital.vmstudio.code.core.git.GitHubWorkflowJob
import digital.vmstudio.code.core.git.GitHubWorkflowRun
import digital.vmstudio.code.core.project.ProjectRepository
import java.io.File
import kotlinx.coroutines.CancellationException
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
)

@HiltViewModel
class GitHubSettingsViewModel @Inject constructor(
    private val github: GitHubRepositoryClient,
    private val projectRepository: ProjectRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GitHubSettingsUiState())
    val uiState: StateFlow<GitHubSettingsUiState> = _uiState.asStateFlow()

    init {
        loadRepositories()
    }

    fun selectRepository(repo: GitHubRepo) {
        _uiState.update { it.copy(selectedRepo = repo, selectedRunJobs = emptyList(), selectedRunId = null) }
        loadActionsForRepo(repo.fullName)
    }

    fun loadActionsForRepo(repoFullName: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true, actionsMessage = null) }
            val workflowsResult = github.listWorkflows(repoFullName)
            val runsResult = github.listWorkflowRuns(repoFullName)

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

            _uiState.update {
                it.copy(
                    isLoadingActions = false,
                    workflows = workflows,
                    workflowRuns = runs,
                    actionsMessage = failures.distinct().joinToString(" • ").takeIf { msg -> msg.isNotBlank() },
                )
            }
        }
    }

    fun triggerBuild(
        workflowFileName: String? = null,
        repo: String? = null,
        branch: String = "main",
        onTriggered: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val targetRepo = repo ?: _uiState.value.selectedRepo?.fullName ?: _uiState.value.repositories.firstOrNull()?.fullName
        if (targetRepo.isNullOrBlank()) {
            onTriggered(false, "No repository selected. Please choose a repository first.")
            return
        }
        val effectiveWorkflow = workflowFileName?.takeIf { it.isNotBlank() } ?: run {
            val activePaths = _uiState.value.workflows
                .filter { it.state.equals("active", ignoreCase = true) }
                .map { it.path.substringAfterLast('/') }
            activePaths.firstOrNull { it.equals("build.yml", ignoreCase = true) }
                ?: activePaths.firstOrNull { it.equals("android.yml", ignoreCase = true) }
                ?: activePaths.firstOrNull { !it.contains("maintenance", ignoreCase = true) }
                ?: "build.yml"
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                when (val result = github.dispatchWorkflow(targetRepo, effectiveWorkflow, branch)) {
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
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActions = true) }
            when (val result = github.createDefaultAndroidWorkflow(repoFullName)) {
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

    fun cancelDeviceAuth() {
        _uiState.update { it.copy(deviceAuth = null, isPollingDeviceAuth = false) }
    }

    fun startDeviceAuth(onCodeReady: (userCode: String, verificationUri: String) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            when (val result = github.requestDeviceCode()) {
                is VmResult.Failure -> {
                    _uiState.update { it.copy(isLoading = false, error = result.error.summary) }
                }
                is VmResult.Success -> {
                    val auth = result.value
                    _uiState.update { it.copy(isLoading = false, deviceAuth = auth, isPollingDeviceAuth = true) }
                    onCodeReady(auth.userCode, auth.verificationUri)
                    pollForDeviceToken(auth.deviceCode, auth.intervalSeconds)
                }
            }
        }
    }

    private fun pollForDeviceToken(deviceCode: String, intervalSeconds: Int) {
        viewModelScope.launch {
            val delayMs = maxOf(intervalSeconds, 5) * 1000L
            while (_uiState.value.isPollingDeviceAuth) {
                delay(delayMs)
                when (val pollResult = github.pollDeviceToken(deviceCode = deviceCode)) {
                    is VmResult.Failure -> {
                        _uiState.update { it.copy(isPollingDeviceAuth = false, error = pollResult.error.summary) }
                        break
                    }
                    is VmResult.Success -> {
                        when (val outcome = pollResult.value) {
                            is GitHubDevicePollResult.Pending -> {
                                // continue polling
                            }
                            is GitHubDevicePollResult.Success -> {
                                _uiState.update { it.copy(isPollingDeviceAuth = false, deviceAuth = null) }
                                setToken(outcome.accessToken)
                                break
                            }
                            is GitHubDevicePollResult.Error -> {
                                _uiState.update { it.copy(isPollingDeviceAuth = false, error = outcome.message) }
                                break
                            }
                        }
                    }
                }
            }
        }
    }

    fun setToken(token: String, onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                when (val result = github.saveToken(token)) {
                    is VmResult.Success -> {
                        _uiState.update { it.copy(hasToken = true) }
                        onSaved()
                        loadRepositories()
                    }
                    is VmResult.Failure -> _uiState.update {
                        it.copy(isLoading = false, error = result.error.summary)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = exception.message ?: "Could not save the GitHub token",
                    )
                }
            }
        }
    }

    fun clearToken(onCleared: () -> Unit = {}) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                when (val result = github.clearToken()) {
                    is VmResult.Success -> {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                hasToken = false,
                                repositories = emptyList(),
                                selectedRepo = null,
                                workflows = emptyList(),
                                workflowRuns = emptyList(),
                                selectedRunJobs = emptyList(),
                                selectedRunId = null,
                                error = null,
                            )
                        }
                        onCleared()
                    }
                    is VmResult.Failure -> _uiState.update {
                        it.copy(isLoading = false, error = result.error.summary)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = exception.message ?: "Could not clear the GitHub token",
                    )
                }
            }
        }
    }

    fun loadRepositories() {
        viewModelScope.launch {
            val tokenExists = github.hasToken()
            if (!tokenExists) {
                _uiState.update { it.copy(isLoading = false, hasToken = false, repositories = emptyList(), error = null) }
                return@launch
            }
            _uiState.update { it.copy(isLoading = true, hasToken = true, error = null) }
            try {
                when (val result = github.repositories()) {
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
