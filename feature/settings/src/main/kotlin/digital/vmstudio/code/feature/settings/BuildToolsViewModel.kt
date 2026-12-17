package digital.vmstudio.code.feature.settings

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.*
import javax.inject.Inject
import kotlinx.coroutines.*

internal data class BuildScope(val account: String?, val repo: GitHubRepository)
internal data class RunDetails(
    val loading: Boolean = false,
    val hint: String? = null,
    val artifacts: List<GitHubArtifact> = emptyList(),
)

@HiltViewModel
internal class BuildToolsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val github: GitHubRepositoryClient,
) : ViewModel() {
    private val prefs by lazy { context.getSharedPreferences("play_certificates", Context.MODE_PRIVATE) }
    private var scope by mutableStateOf<BuildScope?>(null)
    private var operations: Job? = null
    private var signingCheck: Job? = null
    private var transfer: Job? = null
    private var analysis: Job? = null
    private var inspected: Pair<Long, String>? = null
    var details by mutableStateOf<Map<Long, RunDetails>>(emptyMap())
        private set
    var profile by mutableStateOf(PlayProfile())
        private set
    var signingStatus by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var choices by mutableStateOf<List<ApkDetails>>(emptyList())
        private set
    var destination by mutableStateOf<ApkDetails?>(null)
        private set
    var saved by mutableStateOf<ApkDetails?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var downloadRun by mutableStateOf(0L)
        private set
    private var sequence = System.nanoTime()

    fun matches(target: BuildScope) = scope == target

    fun bind(target: BuildScope?) {
        if (scope == target) return
        operations?.cancel()
        operations = SupervisorJob(viewModelScope.coroutineContext[Job])
        discard()
        notice = null
        saved = null
        signingStatus = null
        details = emptyMap()
        inspected = null
        scope = target
        val prefix = target?.repo?.id
        profile = if (target == null) PlayProfile() else PlayProfile(
            prefs.getString("$prefix.id", null).orEmpty(),
            prefs.getString("$prefix.upload", null).orEmpty(),
            prefs.getString("$prefix.play", null).orEmpty(),
        )
    }

    private fun launchAction(action: suspend CoroutineScope.() -> Unit): Job =
        viewModelScope.launch(checkNotNull(operations), block = action)

    fun saveProfile(target: BuildScope, value: PlayProfile) {
        if (!matches(target)) return
        val prefix = target.repo.id
        prefs.edit().putString("$prefix.id", value.appId)
            .putString("$prefix.upload", value.upload)
            .putString("$prefix.play", value.distribution).apply()
        profile = value
    }

    fun checkSigning(target: BuildScope, references: Set<String>) {
        if (!matches(target)) return
        signingCheck?.cancel()
        signingStatus = "Checking repository secret names…"
        signingCheck = launchAction {
            val result = github.signingSecretNames(target.repo.fullName)
            ensureActive()
            signingStatus = when (result) {
                is VmResult.Failure -> "Cannot verify repository secrets. Check access in GitHub."
                is VmResult.Success -> {
                    val missing = references - result.value
                    if (missing.isEmpty()) "All referenced signing names are present. Values and key validity are unverified."
                    else "Absent at repository level · " + missing.joinToString() + ". Also check environment and organization secrets."
                }
            }
        }
    }

    fun inspect(target: BuildScope, run: GitHubWorkflowRun, force: Boolean = false) {
        if (!matches(target)) return
        val outcome = run.conclusion ?: return
        if (outcome !in setOf("failure", "success")) return
        val key = run.id to (run.updatedAt + outcome)
        if (!force && inspected == key) return
        inspected = key
        analysis?.cancel()
        details = details.filterValues { !it.loading } + (run.id to RunDetails(loading = true))
        analysis = launchAction {
            val result = try {
                withContext(Dispatchers.IO) {
                    if (outcome == "failure") diagnose(target.repo.fullName, run.id)
                    else listArtifacts(target.repo.fullName, run.id)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                RunDetails(hint = "Could not inspect this run. Refresh to retry.")
            }
            ensureActive()
            details = details.filterKeys { it != run.id }.entries.toList().takeLast(8)
                .associate { it.key to it.value } + (run.id to result)
        }
    }

    private suspend fun diagnose(repo: String, id: Long): RunDetails {
        val result = github.getWorkflowRunJobs(repo, id)
        val job = (result as? VmResult.Success)?.value?.firstOrNull { it.conclusion == "failure" }
            ?: return RunDetails(hint = "No failed job details available. Check Actions access.")
        val step = job.steps.firstOrNull { it.conclusion == "failure" }?.name ?: job.name
        val hint = when (val log = github.getWorkflowJobLogs(repo, job.id, forDiagnosis = true)) {
            is VmResult.Success -> diagnoseBuild(log.value)
            is VmResult.Failure -> "Log unavailable. Check Actions access or log retention."
        }
        return RunDetails(hint = step.take(90) + "\n" + hint)
    }

    private suspend fun listArtifacts(repo: String, id: Long): RunDetails {
        val result = github.listWorkflowArtifacts(repo, id)
        if (result is VmResult.Failure) return RunDetails(hint = result.error.summary)
        val files = (result as VmResult.Success).value.filter {
            !it.isExpired && it.sizeInBytes in 1..APK_ARCHIVE_LIMIT &&
                !Regex("(?i)(report|build-log|coverage|symbols|mapping|lint)").containsMatchIn(it.name)
        }
        val candidates = files.filter { Regex("(?i)(apk|android|release|debug)").containsMatchIn(it.name) }
            .ifEmpty { files }
        return RunDetails(
            hint = if (candidates.isEmpty()) "No unexpired APK archives under 300 MB found." else null,
            artifacts = candidates,
        )
    }

    fun download(target: BuildScope, run: GitHubWorkflowRun, artifact: GitHubArtifact) {
        if (!matches(target) || busy || details[run.id]?.artifacts?.contains(artifact) != true) return
        discard()
        saved = null
        downloadRun = run.runNumber.toLong()
        busy = true
        notice = "Downloading and checking APK…"
        transfer = launchAction {
            var pending = emptyList<ApkDetails>()
            try {
                withContext(Dispatchers.IO) { pending = github.readBuild(context, target.repo.fullName, artifact) }
                ensureActive()
                choices = pending
                pending = emptyList()
                notice = null
                if (choices.size == 1) choose(choices.single()) else busy = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                busy = false
                notice = (error as? BuildDownloadError)?.message ?: "Invalid or incomplete APK archive. Retry this run."
            } finally {
                pending.forEach { it.file.delete() }
            }
        }
    }

    fun choose(apk: ApkDetails) {
        if (apk !in choices) return
        busy = true
        if (Build.VERSION.SDK_INT >= 29) save(apk, null) else destination = apk
    }

    fun picked(uri: Uri?, token: Long) {
        if (token != sequence) return
        val apk = destination ?: return
        destination = null
        if (uri == null) discard() else save(apk, uri)
    }

    fun pickerToken() = sequence

    private fun save(apk: ApkDetails, uri: Uri?) {
        val number = downloadRun
        notice = "Saving APK…"
        transfer = launchAction {
            try {
                withContext(Dispatchers.IO) { saveBuild(context, apk, number, uri) }
                saved = apk
                notice = if (uri == null) "Run #$number · Saved to Downloads" else "Run #$number · APK saved"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                ensureActive()
                notice = "Could not save APK. Check storage and try again."
            } finally {
                if (isActive) releaseFiles()
            }
        }
    }

    private fun releaseFiles() {
        choices.forEach { it.file.delete() }
        choices = emptyList()
        destination = null
        busy = false
    }

    fun discard() {
        sequence++
        transfer?.cancel()
        releaseFiles()
        notice = null
    }

    override fun onCleared() {
        discard()
    }
}
