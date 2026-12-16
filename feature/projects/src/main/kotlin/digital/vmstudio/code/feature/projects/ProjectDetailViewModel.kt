package digital.vmstudio.code.feature.projects

import android.content.Context
import android.os.Environment
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.whatsapp.EvolutionApiClient
import digital.vmstudio.code.core.connectors.whatsapp.EvolutionConfig
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import digital.vmstudio.code.core.database.dao.AgentTaskDao
import digital.vmstudio.code.core.database.entity.ActivityCategory
import digital.vmstudio.code.core.database.entity.AgentTaskEntity
import digital.vmstudio.code.core.database.entity.AgentTaskStatus
import digital.vmstudio.code.core.database.entity.SshAuthMethod
import digital.vmstudio.code.core.database.entity.TaskPriority
import digital.vmstudio.code.core.database.repository.ActivityRepository
import digital.vmstudio.code.core.git.GitHubPaths
import digital.vmstudio.code.core.git.GitResult
import digital.vmstudio.code.core.git.GitService
import digital.vmstudio.code.core.git.GitStatus
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.sftp.fs.TransferEvent
import digital.vmstudio.code.core.ssh.command.CommandGuard
import digital.vmstudio.code.core.ssh.command.CommandLimits
import digital.vmstudio.code.core.ssh.model.Server
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import digital.vmstudio.code.core.ssh.selection.ServerSelectionResolver
import digital.vmstudio.code.core.update.ApkInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import javax.inject.Inject

data class ApkArtifact(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val modifiedAtSeconds: Long,
    val isRemote: Boolean = true,
    val downloadUrl: String? = null,
    val fromGitHub: Boolean = false,
)

data class ProjectDetailUiState(
    val project: Project? = null,
    val server: Server? = null,
    val tasks: List<AgentTaskEntity> = emptyList(),
    val isSyncing: Boolean = false,
    val gitStatus: GitStatus? = null,
    val isGitLoading: Boolean = false,
    val error: VmError? = null,
    val isAndroidProject: Boolean = false,
    val isBuildingApk: Boolean = false,
    val buildStatusMessage: String? = null,
    val apkArtifacts: List<ApkArtifact> = emptyList(),
    val isDownloadingApk: Boolean = false,
    val notificationMessage: String? = null,
)

@HiltViewModel
@Suppress("LongParameterList")
class ProjectDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val projectRepository: ProjectRepository,
    private val agentTaskDao: AgentTaskDao,
    private val serverRepository: ServerRepository,
    private val serverSelectionResolver: ServerSelectionResolver,
    private val commandGuard: CommandGuard,
    private val gitService: GitService,
    private val activityRepository: ActivityRepository,
    private val remoteFileSystem: RemoteFileSystem,
    private val apkInstaller: ApkInstaller,
    private val evolutionApiClient: EvolutionApiClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val credentialStore: SecureCredentialStore,
    private val gitHubRepositoryClient: digital.vmstudio.code.core.git.GitHubRepositoryClient,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val projectId: String = checkNotNull(savedStateHandle["projectId"])

    private val project = MutableStateFlow<Project?>(null)
    private val server = MutableStateFlow<Server?>(null)
    private val isSyncing = MutableStateFlow(false)
    private val isGitLoading = MutableStateFlow(false)
    private val gitStatus = MutableStateFlow<GitStatus?>(null)
    private val error = MutableStateFlow<VmError?>(null)
    private val isAndroidProject = MutableStateFlow(false)
    private val isBuildingApk = MutableStateFlow(false)
    private val buildStatusMessage = MutableStateFlow<String?>(null)
    private val apkArtifacts = MutableStateFlow<List<ApkArtifact>>(emptyList())
    private val isDownloadingApk = MutableStateFlow(false)
    private val notificationMessage = MutableStateFlow<String?>(null)
    private var githubBuildPollJob: Job? = null
    private val buildStore = context.getSharedPreferences("github_builds", Context.MODE_PRIVATE)
    private var trackedBuild: CloudBuild? = null

    val uiState: StateFlow<ProjectDetailUiState> = combine(
        combine(project, server, agentTaskDao.observeForProject(projectId)) { proj, srv, taskList ->
            Triple(proj, srv, taskList)
        },
        combine(isSyncing, gitStatus, isGitLoading, error) { syncing, status, loading, err ->
            GitCombinedState(syncing, status, loading, err)
        },
        combine(isAndroidProject, isBuildingApk, buildStatusMessage) { android, building, msg ->
            Triple(android, building, msg)
        },
        combine(apkArtifacts, isDownloadingApk, notificationMessage) { artifacts, downloading, note ->
            Triple(artifacts, downloading, note)
        },
    ) { (proj, srv, taskList), gitState, androidInfo, artifactInfo ->
        ProjectDetailUiState(
            project = proj,
            server = srv,
            tasks = taskList,
            isSyncing = gitState.syncing,
            gitStatus = gitState.status,
            isGitLoading = gitState.loading,
            error = gitState.error,
            isAndroidProject = androidInfo.first,
            isBuildingApk = androidInfo.second,
            buildStatusMessage = androidInfo.third,
            apkArtifacts = artifactInfo.first,
            isDownloadingApk = artifactInfo.second,
            notificationMessage = artifactInfo.third,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ProjectDetailUiState(),
    )

    init {
        loadProject()
    }

    private fun loadProject() {
        viewModelScope.launch {
            val proj = projectRepository.get(projectId) ?: run {
                project.value = null
                return@launch
            }
            project.value = proj
            val srvId = proj.serverId
            val isLinux = proj.remotePath.let {
                it.startsWith("/home/") || it.startsWith("/var/") || it.startsWith("/opt/") || it.startsWith("/etc/")
            }

            if (srvId != null && proj.isRemote) {
                when (val result = serverRepository.get(srvId)) {
                    is VmResult.Success -> server.value = result.value
                    is VmResult.Failure -> server.value = null
                }
                loadGitStatus(srvId, proj.remotePath)
            } else if (isLinux) {
                val selected = serverSelectionResolver
                    .select(
                        servers = serverRepository.servers.first(),
                        requestedServerId = srvId,
                        path = proj.remotePath,
                    )
                    .server
                if (selected != null) {
                    server.value = selected
                    if (selected.id != proj.serverId) projectRepository.update(proj.copy(serverId = selected.id))
                    loadGitStatus(selected.id, proj.remotePath)
                }
            } else if (proj.isLocal) {
                server.value = Server(
                    id = RemoteFileSystem.LOCAL_SERVER_ID,
                    name = "This Device (Local Storage)",
                    host = "localhost",
                    port = 0,
                    username = "device",
                    authMethod = SshAuthMethod.PASSWORD,
                )
            }
            checkIfAndroidAndScan(proj)
        }
    }

    private suspend fun fileExistsOnServer(srvId: String, path: String): Boolean {
        val res = remoteFileSystem.exists(srvId, path)
        return res is VmResult.Success && res.value
    }

    private fun checkIfAndroidAndScan(proj: Project) {
        val srvId = proj.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
        viewModelScope.launch {
            val github = GitHubPaths.parseWorkspacePath(proj.remotePath)
            if (github != null) {
                val branch = proj.branch?.takeIf { it.isNotBlank() }
                if (branch == null) {
                    buildStatusMessage.value = "Choose a GitHub branch before building."
                    return@launch
                }
                val tree = gitHubRepositoryClient.getRepositoryTree(github.repoFullName, branch)
                if (tree is VmResult.Failure) {
                    buildStatusMessage.value = tree.error.summary
                    return@launch
                }
                isAndroidProject.value = tree is VmResult.Success &&
                    digital.vmstudio.code.core.git.supportsAndroidBuild(tree.value.filter { it.type == "blob" }.map { it.path })
                if (isAndroidProject.value) {
                    val key = "$projectId/${github.repoFullName}/$branch"
                    val runId = buildStore.getLong("$key/run", 0)
                    val workflow = buildStore.getLong("$key/workflow", 0)
                    if (runId > 0 && workflow > 0) {
                        trackedBuild = CloudBuild(github.repoFullName, branch, workflow, runId)
                        buildStatusMessage.value = "$branch · Run #$runId · Tap Check run to resume."
                    } else buildStatusMessage.value = "${github.repoFullName} · $branch"
                }
                return@launch
            }
            val isAndroid = proj.projectTypeId.contains("android", ignoreCase = true) ||
                (fileExistsOnServer(srvId, "${proj.remotePath}/gradlew") &&
                    (fileExistsOnServer(srvId, "${proj.remotePath}/app/src/main/AndroidManifest.xml") ||
                        fileExistsOnServer(srvId, "${proj.remotePath}/src/main/AndroidManifest.xml")))
            isAndroidProject.value = isAndroid
            if (isAndroid) {
                scanApkArtifacts()
            }
        }
    }

    fun scanApkArtifacts() {
        val proj = project.value ?: return
        val srvId = proj.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
        val basePath = proj.remotePath
        val isGithub = proj.remotePath.startsWith("/github/")
        if (isGithub) {
            val build = trackedBuild
            if (build != null) monitorBuild(build)
            else buildStatusMessage.value = "Start a build to track its APKs."
            return
        }
        viewModelScope.launch {
            val artifacts = mutableListOf<ApkArtifact>()
            run {
                val apkDirs = listOf(
                    "$basePath/app/build/outputs/apk/debug",
                    "$basePath/app/build/outputs/apk/release",
                    "$basePath/build/outputs/apk/debug",
                    "$basePath/build/outputs/apk/release",
                )
                for (dir in apkDirs) {
                    when (val listRes = remoteFileSystem.list(srvId, dir)) {
                        is VmResult.Success -> {
                            val apkEntries = listRes.value.filter { it.name.endsWith(".apk", ignoreCase = true) }
                            apkEntries.forEach { entry ->
                                artifacts.add(
                                    ApkArtifact(
                                        name = entry.name,
                                        path = entry.path,
                                        sizeBytes = entry.sizeBytes,
                                        modifiedAtSeconds = entry.modifiedAtSeconds,
                                        isRemote = proj.isRemote,
                                    ),
                                )
                            }
                        }
                        is VmResult.Failure -> Unit
                    }
                }
            }

            apkArtifacts.value = artifacts
        }
    }

    fun buildAndroidApk() {
        val proj = project.value ?: return
        val srvId = proj.serverId
        val isGithub = proj.remotePath.startsWith("/github/")
        if (isBuildingApk.value || !isAndroidProject.value) return
        if (isGithub) {
            val repo = GitHubPaths.parseWorkspacePath(proj.remotePath)?.repoFullName ?: return
            val branch = proj.branch?.takeIf { it.isNotBlank() } ?: return
            githubBuildPollJob = viewModelScope.launch {
                isBuildingApk.value = true
                try {
                    buildStatusMessage.value = "Checking APK workflows on $branch…"
                    val workflow = gitHubRepositoryClient.apkWorkflow(repo, branch)
                    val result = gitHubRepositoryClient.dispatchTracked(repo, workflow.path, branch)
                    if (result is VmResult.Failure) {
                        buildStatusMessage.value = result.error.summary
                        return@launch
                    }
                    clearCachedApks()
                    trackedBuild = null
                    val key = "$projectId/$repo/$branch"
                    val id = (result as VmResult.Success).value
                    buildStore.edit().putLong("$key/workflow", workflow.id).putLong("$key/run", id ?: 0L).apply()
                    if (id == null) {
                        buildStatusMessage.value = "GitHub accepted the request without a run ID. Check GitHub Actions."
                        return@launch
                    }
                    val build = CloudBuild(repo, branch, workflow.id, id)
                    trackedBuild = build
                    track(build)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    buildStatusMessage.value = exception.message ?: "Unable to track the APK build."
                } finally {
                    isBuildingApk.value = false
                }
            }
            return
        }
        viewModelScope.launch {
            isBuildingApk.value = true
            try {
                if (srvId == null || proj.isLocal) {
                    notificationMessage.value = "Local workspace: Scanning for project APK artifacts..."
                    scanApkArtifacts()
                    return@launch
                }
                buildStatusMessage.value = "Running Gradle assembleDebug on server..."
                val safePath = digital.vmstudio.code.core.ssh.command.shellQuotePath(proj.remotePath)
                val cmd = "cd $safePath && chmod +x ./gradlew && ./gradlew assembleDebug"
                when (val res = commandGuard.run(srvId, cmd, CommandLimits(timeoutMillis = 300_000L))) {
                    is VmResult.Success -> {
                        if (res.value.isSuccess) {
                            buildStatusMessage.value = "Build successful!"
                            activityRepository.record(
                                category = ActivityCategory.PROJECT,
                                title = "Built Android APK",
                                detail = proj.name,
                                serverId = srvId,
                                projectId = projectId,
                            )
                            scanApkArtifacts()
                        } else {
                            val failureDetail = res.value.stderr.ifBlank { res.value.stdout }.takeLast(400)
                            val summary = "Android build failed: ${failureDetail.ifBlank { "Exit code ${res.value.exitCode}" }}"
                            buildStatusMessage.value = null
                            error.value = VmError.Command(
                                summary = summary,
                                exitCode = res.value.exitCode,
                                command = "./gradlew assembleDebug",
                                stderrExcerpt = failureDetail,
                            )
                        }
                    }
                    is VmResult.Failure -> {
                        val summary = "Android build failed: ${res.error.summary}"
                        buildStatusMessage.value = null
                        error.value = VmError.Command(summary = summary, exitCode = 1)
                    }
                }
            } finally {
                isBuildingApk.value = false
            }
        }
    }

    fun downloadAndInstallApk(artifact: ApkArtifact) {
        val proj = project.value ?: return
        val srvId = proj.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
        val safeName = try {
            safeApkDisplayName(artifact.name)
        } catch (e: IllegalArgumentException) {
            error.value = VmError.Validation(summary = "Invalid APK filename", reason = e.message)
            return
        }
        viewModelScope.launch {
            isDownloadingApk.value = true
            try {
                notificationMessage.value = "Preparing $safeName..."
                val downloadsDir = File(context.cacheDir, "downloads").apply { mkdirs() }
                val localApkFile = File(downloadsDir, safeName)

                val failure = transferApk(srvId, artifact, localApkFile)
                if (failure != null) {
                    error.value = failure
                } else if (localApkFile.exists()) {
                    notificationMessage.value = "Installing $safeName..."
                    val installResult = apkInstaller.install(localApkFile)
                    if (installResult is VmResult.Failure) {
                        error.value = installResult.error
                    }
                }
            } finally {
                isDownloadingApk.value = false
            }
        }
    }

    fun downloadApkToPhoneDownloads(artifact: ApkArtifact) {
        val proj = project.value ?: return
        val srvId = proj.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
        val safeName = try {
            safeApkDisplayName(artifact.name)
        } catch (e: IllegalArgumentException) {
            error.value = VmError.Validation(summary = "Invalid APK filename", reason = e.message)
            return
        }
        viewModelScope.launch {
            isDownloadingApk.value = true
            try {
                val publicDownloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS,
                )
                val appDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                val destDir = if (publicDownloads != null && publicDownloads.exists() && publicDownloads.canWrite()) {
                    publicDownloads
                } else if (appDownloads != null && appDownloads.exists() && appDownloads.canWrite()) {
                    appDownloads
                } else {
                    File(context.cacheDir, "downloads").apply { mkdirs() }
                }
                val destFile = File(destDir, safeName)
                val locationName = if (destDir == publicDownloads) "Downloads" else "App Downloads"

                val failure = transferApk(srvId, artifact, destFile)
                if (failure != null) {
                    error.value = failure
                } else {
                    notificationMessage.value = "Saved $safeName to $locationName"
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error.value = VmError.Storage(
                    summary = "Could not save APK to Downloads",
                    reason = e.message,
                    cause = e,
                )
            } finally {
                isDownloadingApk.value = false
            }
        }
    }

    fun sendApkViaWhatsApp(artifact: ApkArtifact) {
        val proj = project.value ?: return
        val srvId = proj.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
        viewModelScope.launch {
            val prefs = preferencesRepository.preferences.first()
            var apiKey: String? = null
            prefs.evolutionApiKeyCredentialId?.let { credId ->
                when (val res = credentialStore.read(credId)) {
                    is VmResult.Success -> {
                        apiKey = res.value.useAsString { it }
                        res.value.wipe()
                    }
                    is VmResult.Failure -> {}
                }
            }
            val instance = prefs.evolutionApiInstance
            val recipient = prefs.evolutionApiRecipientNumber
            if (apiKey.isNullOrBlank() || instance.isNullOrBlank() || recipient.isNullOrBlank()) {
                error.value = VmError.Validation(
                    summary = "WhatsApp not configured",
                    reason = "Please configure your Evolution API credentials and recipient number under Settings > Connectors.",
                )
                return@launch
            }

            val safeName = try {
                safeApkDisplayName(artifact.name)
            } catch (e: IllegalArgumentException) {
                error.value = VmError.Validation(summary = "Invalid APK filename", reason = e.message)
                return@launch
            }

            isDownloadingApk.value = true
            notificationMessage.value = "Preparing APK for WhatsApp..."
            try {
                val tempDir = File(context.cacheDir, "whatsapp_apks").apply { mkdirs() }
                val localApkFile = File(tempDir, safeName)

                val failure = transferApk(srvId, artifact, localApkFile)
                if (failure != null) {
                    error.value = failure
                    return@launch
                }

                notificationMessage.value = "Sending APK to WhatsApp ($recipient)..."
                val config = EvolutionConfig(
                    baseUrl = prefs.evolutionApiBaseUrl,
                    apiKey = apiKey ?: "",
                    instance = instance,
                    recipientNumber = recipient,
                )
                when (val result = evolutionApiClient.sendApk(config, recipient, localApkFile, "📦 *Release APK*: $safeName\nProject: ${proj.name}")) {
                    is VmResult.Success -> {
                        notificationMessage.value = "APK sent to WhatsApp successfully!"
                    }
                    is VmResult.Failure -> {
                        error.value = result.error
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error.value = VmError.Network(
                    summary = "Could not send APK via WhatsApp",
                    reason = e.message,
                )
            } finally {
                isDownloadingApk.value = false
                val tempDir = File(context.cacheDir, "whatsapp_apks")
                val localApkFile = File(tempDir, safeName)
                runCatching { localApkFile.delete() }
            }
        }
    }

    fun loadGitStatus(srvIdOverride: String? = null, pathOverride: String? = null) {
        val proj = project.value ?: return
        val srvId = srvIdOverride ?: proj.serverId ?: return
        val path = pathOverride ?: proj.remotePath
        if (path.isBlank() || proj.isLocal) return
        viewModelScope.launch {
            isGitLoading.value = true
            try {
                when (val result = gitService.status(srvId, path)) {
                    is GitResult.Success -> gitStatus.value = result.value
                    is GitResult.Failure -> gitStatus.value = null
                }
            } finally {
                isGitLoading.value = false
            }
        }
    }

    fun syncGit() {
        val proj = project.value ?: return
        val srvId = proj.serverId ?: return
        if (proj.isLocal) return
        viewModelScope.launch {
            isSyncing.value = true
            try {
                when (val pullResult = gitService.pull(srvId, proj.remotePath)) {
                    is GitResult.Success -> {
                        activityRepository.record(
                            category = ActivityCategory.GIT,
                            title = "Git pulled ${proj.name}",
                            detail = proj.remotePath,
                            serverId = srvId,
                            projectId = projectId,
                        )
                        loadProject()
                    }
                    is GitResult.Failure -> {
                        val msg = "Git pull failed: ${pullResult.error}"
                        error.value = VmError.Command(summary = msg, exitCode = 1)
                    }
                }
            } finally {
                isSyncing.value = false
            }
        }
    }

    fun commitAndPush(message: String) {
        if (message.isBlank()) return
        val proj = project.value ?: return
        val srvId = proj.serverId ?: return
        if (proj.isLocal) return
        viewModelScope.launch {
            isSyncing.value = true
            try {
                when (val addRes = gitService.add(srvId, proj.remotePath)) {
                    is GitResult.Failure -> {
                        val msg = "Git add failed: ${addRes.error}"
                        error.value = VmError.Command(summary = msg, exitCode = 1)
                        return@launch
                    }
                    is GitResult.Success -> Unit
                }
                when (val commitRes = gitService.commit(srvId, proj.remotePath, message)) {
                    is GitResult.Failure -> {
                        val msg = "Git commit failed: ${commitRes.error}"
                        error.value = VmError.Command(summary = msg, exitCode = 1)
                        return@launch
                    }
                    is GitResult.Success -> Unit
                }
                when (val pushRes = gitService.push(srvId, proj.remotePath)) {
                    is GitResult.Failure -> {
                        val msg = "Git push failed: ${pushRes.error}"
                        error.value = VmError.Command(summary = msg, exitCode = 1)
                    }
                    is GitResult.Success -> {
                        activityRepository.record(
                            category = ActivityCategory.GIT,
                            title = "Git committed & pushed",
                            detail = "$message (${proj.name})",
                            serverId = srvId,
                            projectId = projectId,
                        )
                        loadProject()
                    }
                }
            } finally {
                isSyncing.value = false
            }
        }
    }

    fun toggleTask(task: AgentTaskEntity) {
        viewModelScope.launch {
            val newStatus = if (task.status == AgentTaskStatus.COMPLETED) {
                AgentTaskStatus.TODO
            } else {
                AgentTaskStatus.COMPLETED
            }
            agentTaskDao.updateStatus(task.id, newStatus, System.currentTimeMillis())
        }
    }

    fun addTask(title: String, priority: TaskPriority = TaskPriority.NORMAL) {
        val trimmed = title.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val newTask = AgentTaskEntity(
                id = "task_" + UUID.randomUUID().toString().take(TASK_ID_LENGTH),
                projectId = projectId,
                conversationId = null,
                title = trimmed,
                description = "",
                status = AgentTaskStatus.TODO,
                priority = priority,
                createdAtMillis = now,
                updatedAtMillis = now,
            )
            agentTaskDao.upsert(newTask)
        }
    }

    fun deleteTask(taskId: String) {
        viewModelScope.launch {
            agentTaskDao.deleteById(taskId)
        }
    }

    fun updateProjectColor(colorHex: String?) {
        viewModelScope.launch {
            projectRepository.updateColor(projectId, colorHex)
            loadProject()
        }
    }

    fun showTerminalNotice(
        message: String = "Terminal is only available for remote SSH servers. Local shell requires Termux.",
    ) {
        notificationMessage.value = message
    }

    fun dismissMessage() {
        error.value = null
        notificationMessage.value = null
    }

    private fun monitorBuild(build: CloudBuild) {
        if (githubBuildPollJob?.isActive == true || isDownloadingApk.value) return
        githubBuildPollJob = viewModelScope.launch {
            isBuildingApk.value = true
            try {
                track(build)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                buildStatusMessage.value = exception.message ?: "Could not check this run."
            } finally {
                isBuildingApk.value = false
            }
        }
    }

    private suspend fun track(build: CloudBuild) {
        val label = "${build.branch} · #${build.runId}"
        var commit: String? = null
        repeat(120) {
            val status = gitHubRepositoryClient.trackedRun(build.repo, build.runId, build.branch, build.workflowId)
            when (status) {
                is VmResult.Failure -> {
                    buildStatusMessage.value = "$label · ${status.error.summary}. Tap Check run to resume."
                    return
                }
                is VmResult.Success -> {
                    val (phase, sha) = status.value
                    check(commit == null || commit == sha) { "Build revision changed. Check GitHub Actions." }
                    commit = sha
                    buildStatusMessage.value = "$label · ${sha.take(7)} · ${phase.replace('_', ' ')}"
                    if (phase == "success") {
                        clearCachedApks()
                        buildStatusMessage.value = "$label · Checking APK archives…"
                        val files = gitHubRepositoryClient.fetchApks(context, build)
                        apkArtifacts.value = files
                        buildStatusMessage.value = if (files.isEmpty()) "$label · No installable APK found."
                            else "$label · ${sha.take(7)} · ${files.size} APK(s)"
                        return
                    }
                    if (phase !in setOf("queued", "in_progress", "waiting", "pending", "requested")) return
                }
            }
            delay(15_000L)
        }
        buildStatusMessage.value = "$label · Monitoring paused. Tap Check run to resume."
    }

    private fun clearCachedApks() {
        apkArtifacts.value.filter { it.fromGitHub }.forEach { File(it.path).delete() }
        apkArtifacts.value = emptyList()
    }

    override fun onCleared() {
        clearCachedApks()
        super.onCleared()
    }

    private suspend fun transferApk(server: String, artifact: ApkArtifact, target: File): VmError? {
        if (artifact.fromGitHub) {
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    require(artifact in apkArtifacts.value)
                    File(artifact.path).copyTo(target, overwrite = true)
                    null
                } catch (exception: Exception) {
                    VmError.Storage(summary = "Could not copy the APK. Check the run again.", reason = exception.message)
                }
            }
        }
        var last: TransferEvent? = null
        remoteFileSystem.download(server, artifact.path, target, resume = false).collect { last = it }
        return apkTransferFailure(last)
    }

    companion object {
        private const val TASK_ID_LENGTH = 8
    }
}

private data class GitCombinedState(
    val syncing: Boolean,
    val status: GitStatus?,
    val loading: Boolean,
    val error: VmError?,
)

internal fun safeApkDisplayName(name: String): String {
    if (!name.lowercase().endsWith(".apk") || name.contains('/') || name.contains('\\') || name.contains("..")) {
        throw IllegalArgumentException("Invalid APK filename: $name")
    }
    return name
}

internal fun apkTransferFailure(event: TransferEvent?): VmError? = when (event) {
    is TransferEvent.Completed -> null
    is TransferEvent.Failed -> event.error
    else -> VmError.FileSystem(
        summary = "Transfer did not complete successfully",
        reason = "The APK download stream was interrupted before completion.",
    )
}


