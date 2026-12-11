package digital.vmstudio.code.feature.settings

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.ai.omniroute.OmniRouteImageClient
import digital.vmstudio.code.core.ai.omniroute.ImageGenerationResult
import digital.vmstudio.code.core.ai.omniroute.PendingImageJob
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.entity.ProjectLocation
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.project.ProjectRepository
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.sftp.fs.TransferEvent
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ImageStudioScreen(viewModel: ImageStudioViewModel = hiltViewModel()) {
    var prompt by rememberSaveable { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var projectMenuOpen by remember { mutableStateOf(false) }
    val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.let(viewModel::save)
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row {
            TextButton(onClick = { menuOpen = true }, enabled = viewModel.models.isNotEmpty() && !viewModel.isBusy) {
                Text(viewModel.selectedModel ?: "Choose an image model", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                viewModel.models.forEach { id ->
                    DropdownMenuItem(text = { Text(id) }, onClick = {
                        viewModel.selectModel(id)
                        menuOpen = false
                    })
                }
            }
        }
        TextButton(onClick = viewModel::refresh, enabled = !viewModel.isBusy) {
            Text(if (viewModel.isLoading) "Loading models…" else "Refresh image models")
        }
        OutlinedTextField(
            value = prompt,
            onValueChange = { if (it.length <= 4000) prompt = it },
            label = { Text("Describe the image") },
            minLines = 3,
            enabled = !viewModel.isBusy,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "One image per request. Your gateway key’s pricing and limits apply.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !viewModel.isBusy && !viewModel.hasPendingJob && viewModel.selectedModel != null && prompt.isNotBlank(),
                onClick = { viewModel.generate(prompt) },
            ) { Text(if (viewModel.isGenerating) "Generating…" else "Generate image") }
            if (viewModel.isGenerating) TextButton(onClick = viewModel::cancel) { Text("Cancel") }
        }
        if (viewModel.hasPendingJob && !viewModel.isBusy) {
            Row {
                TextButton(onClick = viewModel::resumeJob) { Text("Check image job") }
                TextButton(onClick = viewModel::forgetJob) { Text("Forget job") }
            }
        }
        viewModel.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        viewModel.preview?.let { image ->
            val bitmap = remember(image) { image.asImageBitmap() }
            Image(bitmap, contentDescription = "Generated image", modifier = Modifier.fillMaxWidth())
            Button(enabled = !viewModel.isBusy, onClick = {
                viewModel.createSaveIntent()?.let { saveDocument.launch(it) }
            }) { Text("Save image") }
            if (viewModel.projects.isNotEmpty()) {
                androidx.compose.foundation.layout.Box {
                    TextButton(enabled = !viewModel.isBusy, onClick = { projectMenuOpen = true }) { Text("Save to project") }
                    DropdownMenu(expanded = projectMenuOpen, onDismissRequest = { projectMenuOpen = false }) {
                        viewModel.projects.forEach { project ->
                            DropdownMenuItem(text = { Text(project.name) }, onClick = {
                                projectMenuOpen = false
                                viewModel.saveToProject(project.id)
                            })
                        }
                    }
                }
            }
        }
    }
}

@HiltViewModel
class ImageStudioViewModel @Inject constructor(
    private val gateway: OmniRouteImageClient,
    private val projectRepository: ProjectRepository,
    private val fileSystem: RemoteFileSystem,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    var models by mutableStateOf<List<String>>(emptyList())
        private set
    var projects by mutableStateOf<List<Project>>(emptyList())
        private set
    var selectedModel by mutableStateOf<String?>(null)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isGenerating by mutableStateOf(false)
        private set
    private var isSaving by mutableStateOf(false)
    val isBusy get() = isLoading || isGenerating || isSaving
    var message by mutableStateOf<String?>(null)
        private set
    var preview by mutableStateOf<Bitmap?>(null)
        private set
    private var imageBytes: ByteArray? = null
    private var mimeType: String? = null
    private var generation: Job? = null
    private val jobPreferences = context.getSharedPreferences("image_studio_job", Context.MODE_PRIVATE)
    private var pendingJob by mutableStateOf(readPendingJob())
    val hasPendingJob get() = pendingJob != null

    init {
        if (hasPendingJob) resumeJob() else refresh()
        viewModelScope.launch {
            projectRepository.observeAll().collect { list ->
                projects = list.filter { project ->
                    project.remotePath.isNotBlank() &&
                        !project.remotePath.startsWith("/github/") && !project.remotePath.startsWith("/vmhub/") &&
                        when (project.location) {
                            ProjectLocation.LOCAL -> project.serverId == null || project.serverId == RemoteFileSystem.LOCAL_SERVER_ID
                            ProjectLocation.REMOTE_SSH -> !RemoteFileSystem.isLocalServer(project.serverId)
                            ProjectLocation.CONNECTOR -> false
                        }
                }
            }
        }
    }

    fun refresh() {
        if (isBusy) return
        isLoading = true
        message = null
        viewModelScope.launch {
            try {
                when (val result = gateway.listModels()) {
                    is VmResult.Success -> {
                        models = result.value
                        selectedModel = selectedModel?.takeIf { it in models } ?: models.firstOrNull()
                        if (models.isEmpty()) message = "The gateway did not advertise image models."
                    }
                    is VmResult.Failure -> message = result.error.summary
                }
            } finally { isLoading = false }
        }
    }

    fun selectModel(model: String) {
        if (!isBusy && model in models) selectedModel = model
    }

    fun generate(prompt: String) {
        val model = selectedModel ?: return
        if (isBusy || hasPendingJob || prompt.isBlank() || prompt.length > 4000) return
        isGenerating = true
        message = null
        generation = viewModelScope.launch {
            try {
                followJob(gateway.generate(model, prompt))
            } finally { isGenerating = false }
        }
    }

    fun cancel() {
        generation?.cancel()
        message = "Stopped waiting. The gateway may still complete or charge for this request."
    }

    fun resumeJob() {
        val job = pendingJob ?: return
        if (isBusy) return
        isGenerating = true
        generation = viewModelScope.launch {
            try {
                followJob(gateway.poll(job))
                if (!hasPendingJob && preview != null && models.isEmpty()) {
                    isGenerating = false
                    refresh()
                }
            } finally { isGenerating = false }
        }
    }

    fun forgetJob() {
        if (isBusy) return
        savePendingJob(null)
        message = "Stopped tracking this job. The gateway may still finish it."
    }

    private suspend fun followJob(initial: VmResult<ImageGenerationResult>) {
        var result = initial
        var checks = 0
        while (true) {
            when (val current = result) {
                is VmResult.Failure -> {
                    message = current.error.summary
                    return
                }
                is VmResult.Success -> when (val value = current.value) {
                    is ImageGenerationResult.Ready -> {
                        if (showImage(value.bytes)) savePendingJob(null)
                        return
                    }
                    is ImageGenerationResult.Pending -> {
                        savePendingJob(value.job)
                        message = "The gateway is processing your image. Reopen Image Studio to resume checking."
                        if (checks == MAX_STATUS_CHECKS) return
                        checks++
                        delay(3_000)
                        result = gateway.poll(value.job)
                    }
                }
            }
        }
    }

    private fun readPendingJob(): PendingImageJob? {
        val gateway = jobPreferences.getString("gateway", null) ?: return null
        val credential = jobPreferences.getString("credential", null) ?: return null
        val path = jobPreferences.getString("status_path", null) ?: return null
        return PendingImageJob(gateway, credential, path)
    }

    private fun savePendingJob(job: PendingImageJob?) {
        if (pendingJob == job) return
        jobPreferences.edit().clear().apply {
            if (job != null) {
                putString("gateway", job.gateway)
                putString("credential", job.credentialId)
                putString("status_path", job.statusPath)
            }
        }.apply()
        pendingJob = job
    }

    private suspend fun showImage(bytes: ByteArray): Boolean {
        val (image, mime) = withContext(Dispatchers.Default) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val mime = options.outMimeType
            val dimension = maxOf(options.outWidth, options.outHeight)
            if (mime !in SUPPORTED_FORMATS || dimension !in 1..16_384) return@withContext null to null
            options.inSampleSize = Integer.highestOneBit(maxOf(1, dimension / 512))
            options.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) to mime
        }
        if (image == null || mime == null) {
            message = "The gateway returned an unsupported or oversized image."
            return false
        }
        preview = image
        imageBytes = bytes
        mimeType = mime
        return true
    }

    fun createSaveIntent(): Intent? {
        val mime = mimeType ?: return null
        return Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, "xcodes-image.${SUPPORTED_FORMATS.getValue(mime)}")
        }
    }

    fun save(uri: Uri) {
        val bytes = imageBytes ?: return
        if (isBusy) return
        isSaving = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri) ?: throw IOException()
                    stream.use { it.write(bytes) }
                }
                message = "Image saved."
            } catch (_: IOException) {
                message = "Could not save the image at that location."
            } catch (_: SecurityException) {
                message = "Permission to save at that location was denied."
            } finally { isSaving = false }
        }
    }

    fun saveToProject(projectId: String) {
        val bytes = imageBytes ?: return
        val project = projects.firstOrNull { it.id == projectId } ?: return
        val mime = mimeType ?: return
        val extension = SUPPORTED_FORMATS.getValue(mime)
        if (isBusy) return
        isSaving = true
        val name = "xcodes-image-${UUID.randomUUID()}.$extension"
        val destination = "${project.remotePath.trimEnd('/')}/$name"
        val staging = "$destination.part"
        val server = project.serverId ?: RemoteFileSystem.LOCAL_SERVER_ID
        viewModelScope.launch {
            var temporary: File? = null
            var needsRemoteCleanup = false
            try {
                val source = withContext(Dispatchers.IO) {
                    File.createTempFile("xcodes-image-", ".$extension", context.cacheDir).also {
                        temporary = it
                        it.writeBytes(bytes)
                    }
                }
                needsRemoteCleanup = true
                when (val upload = fileSystem.upload(server, source, staging, resume = false).lastOrNull()) {
                    is TransferEvent.Completed -> when (val moved = fileSystem.rename(server, staging, destination)) {
                        is VmResult.Success -> {
                            needsRemoteCleanup = false
                            message = "Saved $name in ${project.name}."
                        }
                        is VmResult.Failure -> message = moved.error.summary
                    }
                    is TransferEvent.Failed -> message = upload.error.summary
                    else -> message = "The project upload did not complete."
                }
            } catch (_: IOException) {
                message = "Could not write the image to the project."
            } catch (_: SecurityException) {
                message = "Permission to write to the project was denied."
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    temporary?.delete()
                    if (needsRemoteCleanup) fileSystem.delete(server, staging)
                }
                isSaving = false
            }
        }
    }

    private companion object {
        const val MAX_STATUS_CHECKS = 20
        val SUPPORTED_FORMATS = mapOf("image/png" to "png", "image/jpeg" to "jpg", "image/webp" to "webp")
    }
}
