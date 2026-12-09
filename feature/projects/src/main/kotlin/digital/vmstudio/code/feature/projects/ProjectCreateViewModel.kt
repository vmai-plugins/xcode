package digital.vmstudio.code.feature.projects

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.dao.GitRepositoryDao
import digital.vmstudio.code.core.database.entity.GitRepositoryEntity
import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubAuthState
import digital.vmstudio.code.core.git.GitHubPaths
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ssh.command.CommandGuard
import digital.vmstudio.code.core.ssh.command.CommandLimits
import digital.vmstudio.code.core.ssh.command.shellQuotePath
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import digital.vmstudio.code.core.ssh.selection.ServerSelectionResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import digital.vmstudio.code.core.voice.VoiceManager
import javax.inject.Inject

enum class ProjectSource {
    WORDPRESS,
    GITHUB,
    LOCAL,
    GDRIVE,
    VPS,
    LINKED,
    EMPTY,
}

data class ProjectCreateUiState(
    val source: ProjectSource = ProjectSource.LOCAL,
    val name: String = "",
    val remotePath: String = "",
    val servers: List<ServerOption> = emptyList(),
    val selectedServerId: String? = RemoteFileSystem.LOCAL_SERVER_ID,
    val githubUrl: String = "",
    val branch: String = "main",
    val environment: ServerEnvironment = ServerEnvironment.DEVELOPMENT,
    val runtime: String = "Node.js",
    val packageManager: String = "npm",
    val colorHex: String = "#6366F1",
    val runSetup: Boolean = true,
    val setupCommand: String = "npm install",
    val statusMessage: String? = null,
    val isSaving: Boolean = false,
    val createdProjectId: String? = null,
    val nameError: String? = null,
    val pathError: String? = null,
    val githubUrlError: String? = null,
    val error: VmError? = null,
) {
    val canCreate: Boolean
        get() = name.isNotBlank() &&
            remotePath.isNotBlank() &&
            selectedServerId != null &&
            (source != ProjectSource.GITHUB || githubUrl.isNotBlank()) &&
            !isSaving
}

@HiltViewModel
class ProjectCreateViewModel @Inject constructor(
    private val projects: ProjectRepository,
    private val servers: ServerRepository,
    private val serverSelectionResolver: ServerSelectionResolver,
    private val commandGuard: CommandGuard,
    private val gitRepositoryDao: GitRepositoryDao,
    private val githubClient: digital.vmstudio.code.core.git.GitHubRepositoryClient,
    private val gitHubAuthCoordinator: GitHubAuthCoordinator,
    private val voice: VoiceManager,
    @ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProjectCreateUiState())
    val uiState: StateFlow<ProjectCreateUiState> = _uiState.asStateFlow()
    val githubAuthState: StateFlow<GitHubAuthState> = gitHubAuthCoordinator.state

    init {
        savedStateHandle.get<String>(ARG_GITHUB_URL)?.takeIf { it.isNotBlank() }?.let { url ->
            setGithubUrl(url)
            setSource(ProjectSource.GITHUB)
        }
        savedStateHandle.get<String>(ARG_GITHUB_BRANCH)?.takeIf { it.isNotBlank() }?.let { branch ->
            setBranch(branch)
        }
        if (savedStateHandle.get<String>(ARG_MODE) == MODE_LINK) {
            setSource(ProjectSource.LINKED)
        }
        viewModelScope.launch {
            val list = servers.servers.first().toServerOptions()
            val localOption = ServerOption(
                id = RemoteFileSystem.LOCAL_SERVER_ID,
                name = "This Device (Local Storage)",
                target = "Local Phone Storage",
            )
            val allServers = listOf(localOption) + list
            val chosenServerId = serverSelectionResolver
                .select(servers = servers.servers.first())
                .server
                ?.id
                ?: RemoteFileSystem.LOCAL_SERVER_ID
            _uiState.update { state ->
                val selectedServerId = state.selectedServerId?.takeIf { it != RemoteFileSystem.LOCAL_SERVER_ID }
                    ?: chosenServerId
                val isLocal = selectedServerId == RemoteFileSystem.LOCAL_SERVER_ID
                val defaultPath = defaultProjectPath(isLocal, state.name)
                state.copy(
                    servers = allServers,
                    selectedServerId = selectedServerId,
                    remotePath = state.remotePath.ifBlank { defaultPath },
                )
            }
        }
    }

    fun connectGitHub(openUrl: (String) -> Unit) {
        gitHubAuthCoordinator.startOneClickSignIn(openUrl = openUrl)
    }

    fun cancelGitHubSignIn() {
        gitHubAuthCoordinator.cancelSignIn()
    }

    fun selectGithubRepo(repo: GitHubRepository) {
        val repoShortName = repo.fullName.substringAfterLast('/')
        _uiState.update { state ->
            val isLocal = RemoteFileSystem.isLocalServer(state.selectedServerId)
            state.copy(
                source = ProjectSource.GITHUB,
                githubUrl = repo.cloneUrl,
                branch = repo.defaultBranch,
                githubUrlError = null,
                name = if (state.name.isBlank()) repoShortName else state.name,
                remotePath = if (isDefaultOrBlankPath(state.remotePath)) {
                    defaultProjectPath(isLocal, repoShortName)
                } else {
                    state.remotePath
                },
            )
        }
    }

    fun setSource(source: ProjectSource) {
        if (source == ProjectSource.GITHUB &&
            gitHubAuthCoordinator.state.value.isConnected &&
            gitHubAuthCoordinator.state.value.repositories.isEmpty()
        ) {
            viewModelScope.launch { gitHubAuthCoordinator.refreshRepositories(forceRefresh = false) }
        }
        _uiState.update { state ->
            val isLocalTarget = source == ProjectSource.LOCAL || source == ProjectSource.GDRIVE
            val targetServerId = if (isLocalTarget) {
                RemoteFileSystem.LOCAL_SERVER_ID
            } else {
                state.servers.firstOrNull { it.id != RemoteFileSystem.LOCAL_SERVER_ID }?.id
                    ?: state.selectedServerId ?: RemoteFileSystem.LOCAL_SERVER_ID
            }
            val newPath = when (source) {
                ProjectSource.WORDPRESS -> "/vmhub/${state.name.ifBlank { "project" }}"
                ProjectSource.LOCAL -> defaultProjectPath(isLocal = true, state.name)
                ProjectSource.GDRIVE -> defaultProjectPath(isLocal = true, state.name)
                ProjectSource.VPS -> "~/projects/${state.name.ifBlank { "vps-app" }}"
                ProjectSource.GITHUB -> defaultProjectPath(RemoteFileSystem.isLocalServer(targetServerId), state.name)
                else -> state.remotePath
            }
            state.copy(
                source = source,
                selectedServerId = targetServerId,
                remotePath = newPath,
                githubUrlError = null,
            )
        }
    }

    fun setColor(hex: String) {
        _uiState.update { it.copy(colorHex = hex) }
    }

    fun setName(name: String) {
        _uiState.update {
            val isLocal = RemoteFileSystem.isLocalServer(it.selectedServerId)
            val path = if (isDefaultOrBlankPath(it.remotePath)) {
                defaultProjectPath(isLocal, name)
            } else {
                it.remotePath
            }
            it.copy(name = name, nameError = null, remotePath = path)
        }
    }

    fun setRemotePath(path: String) {
        _uiState.update { it.copy(remotePath = path, pathError = null) }
    }

    fun setServerId(serverId: String) {
        _uiState.update { state ->
            val isLocal = RemoteFileSystem.isLocalServer(serverId)
            val newPath = if (isDefaultOrBlankPath(state.remotePath)) {
                defaultProjectPath(isLocal, state.name)
            } else {
                state.remotePath
            }
            state.copy(selectedServerId = serverId, remotePath = newPath)
        }
    }

    fun selectServer(serverId: String) {
        setServerId(serverId)
    }

    fun setGithubUrl(url: String) {
        val repoName = deriveRepoName(url)
        _uiState.update { state ->
            val isLocal = RemoteFileSystem.isLocalServer(state.selectedServerId)
            val defaultPath = defaultProjectPath(isLocal, repoName)
            val updatedName = if (state.name.isBlank() && repoName.isNotBlank()) repoName else state.name
            val updatedPath = if (isDefaultOrBlankPath(state.remotePath) && repoName.isNotBlank()) {
                defaultPath
            } else {
                state.remotePath
            }
            state.copy(
                githubUrl = url,
                githubUrlError = null,
                name = updatedName,
                remotePath = updatedPath,
            )
        }
    }

    fun setBranch(branch: String) {
        _uiState.update { it.copy(branch = branch) }
    }

    fun setEnvironment(env: ServerEnvironment) {
        _uiState.update { it.copy(environment = env) }
    }

    fun setRuntime(runtime: String) {
        val defaultSetup = defaultSetupCommandFor(runtime)
        _uiState.update {
            it.copy(
                runtime = runtime,
                packageManager = when (runtime) {
                    "Node.js" -> "npm"
                    "Python" -> "pip"
                    "Go" -> "go"
                    "Rust" -> "cargo"
                    "Java" -> "gradle"
                    "Flutter" -> "flutter"
                    else -> it.packageManager
                },
                setupCommand = defaultSetup.ifBlank { it.setupCommand },
                runSetup = defaultSetup.isNotBlank(),
            )
        }
    }

    fun setPackageManager(packageManager: String) {
        _uiState.update { it.copy(packageManager = packageManager) }
    }

    fun setRunSetup(runSetup: Boolean) {
        _uiState.update { it.copy(runSetup = runSetup) }
    }

    fun setSetupCommand(command: String) {
        _uiState.update { it.copy(setupCommand = command) }
    }

    fun selectLocalFolder(uri: String, folderName: String) {
        _uiState.update { state ->
            val chosenName = if (state.name.isBlank() && folderName.isNotBlank()) folderName else state.name
            state.copy(
                selectedServerId = RemoteFileSystem.LOCAL_SERVER_ID,
                remotePath = uri,
                name = chosenName,
                pathError = null,
                nameError = null,
                error = null,
            )
        }
    }

    fun reportFolderAccessError(message: String) {
        _uiState.update {
            it.copy(
                pathError = message,
                error = VmError.FileSystem(
                    summary = "Failed to access chosen folder",
                    path = it.remotePath,
                    reason = message,
                    suggestedAction = "Please grant folder permission or choose another folder.",
                ),
            )
        }
    }

    fun create() {
        val state = _uiState.value
        val serverId = state.selectedServerId ?: return
        if (state.name.isBlank()) {
            _uiState.update { it.copy(nameError = "Name cannot be empty") }
            return
        }
        if (state.remotePath.isBlank()) {
            _uiState.update { it.copy(pathError = "Remote path cannot be empty") }
            return
        }
        if (state.source == ProjectSource.GITHUB && state.githubUrl.isBlank()) {
            _uiState.update { it.copy(githubUrlError = "Repository URL cannot be empty") }
            return
        }

        viewModelScope.launch {
            executeProjectCreation(serverId)
        }
    }

    private fun creationStatusMessage(source: ProjectSource, isLocal: Boolean): String = when (source) {
        ProjectSource.GITHUB -> if (isLocal) {
            "Downloading repository from GitHub to phone..."
        } else {
            "Cloning repository..."
        }
        ProjectSource.WORDPRESS -> "Connecting to VM Project Hub (vmstudio.digital)..."
        ProjectSource.LOCAL -> "Initializing local workspace on phone..."
        ProjectSource.GDRIVE -> "Connecting Google Drive workspace..."
        ProjectSource.VPS -> "Creating remote cloud workspace on VPS..."
        ProjectSource.LINKED -> if (isLocal) "Verifying phone folder..." else "Verifying remote directory..."
        ProjectSource.EMPTY -> if (isLocal) "Creating phone directory..." else "Creating directory..."
    }

    private suspend fun executeProjectCreation(serverId: String) {
        val state = _uiState.value
        val normalizedRepoUrl = normalizeGitHubUrl(state.githubUrl)
        val isLocal = RemoteFileSystem.isLocalServer(serverId)

        _uiState.update {
            val status = creationStatusMessage(state.source, isLocal)
            voice.speakNaturally(status)
            it.copy(
                isSaving = true,
                statusMessage = status,
                nameError = null,
                pathError = null,
                githubUrlError = null,
                error = null,
            )
        }

        try {
            if (state.source == ProjectSource.GITHUB) {
                val cloneResult = cloneProject(serverId, normalizedRepoUrl, state.branch, state.remotePath)
                if (cloneResult is VmResult.Failure) {
                    _uiState.update {
                        it.copy(
                            statusMessage = null,
                            error = cloneResult.error,
                        )
                    }
                    return
                }
            } else if (state.source == ProjectSource.EMPTY || state.source == ProjectSource.LOCAL || state.source == ProjectSource.VPS || state.source == ProjectSource.GDRIVE) {
                val mkdirResult = createDirectory(serverId, state.remotePath)
                if (mkdirResult is VmResult.Failure && !isLocal) {
                    _uiState.update {
                        it.copy(
                            statusMessage = null,
                            error = mkdirResult.error,
                        )
                    }
                    return
                }
            }

            if (state.runSetup && state.setupCommand.isNotBlank() && !isLocal) {
                val setupStatus = "Running ${state.setupCommand}..."
                _uiState.update { it.copy(statusMessage = setupStatus) }
                voice.speakNaturally("Running setup command")
                commandGuard.run(
                    serverId = serverId,
                    command = "cd ${escapePath(state.remotePath)} && ${state.setupCommand}",
                    limits = CommandLimits.LONG_RUNNING,
                )
            }

            val finalStatus = "Saving workspace configuration..."
            _uiState.update { it.copy(statusMessage = finalStatus) }
            voice.speakNaturally("Saving workspace configuration")
            when (val result = projects.create(
                name = state.name.trim(),
                serverId = serverId,
                remotePath = state.remotePath.trim(),
                branch = state.branch.takeIf { it.isNotBlank() },
                environment = state.environment,
                runtime = state.runtime,
                packageManager = state.packageManager,
            )) {
                is VmResult.Success -> {
                    val createdId = result.value
                    if (createdId.isNotBlank()) {
                        voice.speakNaturally("Project ${state.name} created successfully")
                    }
                    if (state.colorHex.isNotBlank()) {
                        projects.updateColor(createdId, state.colorHex)
                    }
                    if (state.source == ProjectSource.GITHUB && state.githubUrl.isNotBlank()) {
                        gitRepositoryDao.upsert(
                            GitRepositoryEntity(
                                id = UUID.randomUUID().toString(),
                                projectId = createdId,
                                workingTreePath = state.remotePath.trim(),
                                remoteName = "origin",
                                remoteUrl = normalizedRepoUrl,
                                defaultBranch = state.branch,
                                currentBranch = state.branch,
                            ),
                        )
                    }
                    _uiState.update { it.copy(statusMessage = null, createdProjectId = createdId) }
                }
                is VmResult.Failure -> {
                    voice.speakNaturally("Failed to create project")
                    _uiState.update { it.copy(statusMessage = null, error = result.error) }
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            _uiState.update {
                it.copy(
                    statusMessage = null,
                    error = VmError.Unexpected(summary = "Failed to create project: ${t.message ?: "Unknown error"}"),
                )
            }
        } finally {
            _uiState.update { it.copy(isSaving = false) }
        }
    }

    private suspend fun cloneProject(
        serverId: String,
        repoUrl: String,
        branch: String,
        remotePath: String,
    ): VmResult<Unit> {
        val isLocal = RemoteFileSystem.isLocalServer(serverId)
        if (isLocal) {
            return downloadAndExtractZip(repoUrl, branch, File(remotePath))
        }
        val branchArg = if (branch.isNotBlank()) "-b ${escapePath(branch)}" else ""
        val cloneCommand = "git clone $branchArg ${escapePath(repoUrl)} ${escapePath(remotePath)}"
        val result = commandGuard.run(
            serverId = serverId,
            command = cloneCommand,
            limits = CommandLimits.LONG_RUNNING,
        )
        return when (result) {
            is VmResult.Success -> {
                if (result.value.isSuccess) {
                    VmResult.Success(Unit)
                } else {
                    VmResult.Failure(
                        VmError.Command(
                            summary = "Failed to clone repository",
                            command = cloneCommand,
                            exitCode = result.value.exitCode,
                            stderrExcerpt = result.value.stderr,
                            suggestedAction = "Check the repository URL and your SSH permissions.",
                        ),
                    )
                }
            }
            is VmResult.Failure -> result
        }
    }

    private suspend fun downloadAndExtractZip(
        repoUrl: String,
        branch: String,
        targetDir: File,
    ): VmResult<Unit> {
        val coordinates = GitHubPaths.extractRepoCoordinates(repoUrl)
            ?: return VmResult.Success(Unit)
        val repoFullName = "${coordinates.first}/${coordinates.second}"
        val effectiveBranch = branch.ifBlank { "main" }
        return when (
            val res = githubClient.cloneRepositoryToPhone(
                repoFullName = repoFullName,
                destinationDirectory = targetDir,
                ref = effectiveBranch,
                allowUnauthenticatedPublicFallback = true,
            )
        ) {
            is VmResult.Success -> VmResult.Success(Unit)
            is VmResult.Failure -> res
        }
    }

    private suspend fun createDirectory(serverId: String, remotePath: String): VmResult<Unit> {
        val isLocal = RemoteFileSystem.isLocalServer(serverId)
        if (isLocal) {
            return try {
                File(remotePath).mkdirs()
                VmResult.Success(Unit)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                VmResult.Failure(
                    VmError.Command(
                        summary = "Failed to create directory",
                        command = "mkdir -p $remotePath",
                        suggestedAction = "Check storage permissions: ${e.message}",
                    )
                )
            }
        }
        val result = commandGuard.run(
            serverId = serverId,
            command = "mkdir -p ${escapePath(remotePath)}",
            limits = CommandLimits.QUICK,
        )
        return when (result) {
            is VmResult.Success -> {
                if (result.value.isSuccess) {
                    VmResult.Success(Unit)
                } else {
                    VmResult.Failure(
                        VmError.Command(
                            summary = "Failed to create directory",
                            command = "mkdir -p $remotePath",
                            exitCode = result.value.exitCode,
                            stderrExcerpt = result.value.stderr,
                            suggestedAction = "Check write permissions for the directory path.",
                        ),
                    )
                }
            }
            is VmResult.Failure -> result
        }
    }
    private fun escapePath(path: String): String = shellQuotePath(path)

    private fun normalizeGitHubUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.matches(Regex("^[a-zA-Z0-9_-]+/[a-zA-Z0-9_.-]+$")) ->
                "https://github.com/$trimmed.git"
            trimmed.startsWith("github.com/") ->
                "https://$trimmed"
            else -> trimmed
        }
    }

    private fun isDefaultOrBlankPath(path: String): Boolean =
        path.isBlank() ||
            path.startsWith("~/projects/") ||
            path.startsWith("/sdcard/VMStudio/") ||
            path.contains("/projects/")

    private fun localProjectsDir(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "projects").apply { mkdirs() }
    }

    private fun defaultProjectPath(isLocal: Boolean, name: String): String {
        val safeName = name.ifBlank { "my-project" }
        return if (isLocal) {
            File(localProjectsDir(), safeName).absolutePath
        } else {
            "~/projects/$safeName"
        }
    }

    private fun deriveRepoName(url: String): String {
        val cleaned = url.trim().removeSuffix("/").removeSuffix(".git")
        return cleaned.substringAfterLast("/").substringAfterLast(":")
    }

    private fun defaultSetupCommandFor(runtime: String): String = when (runtime) {
        "Node.js" -> "npm install"
        "Python" -> "pip install -r requirements.txt"
        "Go" -> "go mod download"
        "Rust" -> "cargo build"
        "Java" -> "./gradlew build"
        "Flutter" -> "flutter pub get"
        else -> ""
    }

    companion object {
        const val ARG_GITHUB_URL = "githubUrl"
        const val ARG_GITHUB_BRANCH = "githubBranch"
        const val ARG_MODE = "mode"
        const val MODE_LINK = "link"
    }
}






