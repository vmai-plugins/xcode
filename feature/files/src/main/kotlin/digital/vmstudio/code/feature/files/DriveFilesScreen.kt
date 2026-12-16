package digital.vmstudio.code.feature.files

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.ContentResolver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.text.style.TextOverflow
import digital.vmstudio.code.core.connectors.drive.DriveCollection
import digital.vmstudio.code.core.connectors.drive.GoogleDriveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.common.result.map
import digital.vmstudio.code.core.connectors.drive.GoogleDriveClient
import digital.vmstudio.code.core.connectors.google.GoogleWorkspaceTokenProvider
import digital.vmstudio.code.core.project.VmProjectHubClient
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

const val ARG_PERSONAL_DRIVE = "personalDrive"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveFilesScreen(
    onOpenMenu: () -> Unit,
    onOpenDeviceFiles: () -> Unit,
    onConnectDrive: () -> Unit,
    onSignInToHub: () -> Unit,
    onNavigateBack: (() -> Unit)? = null,
    viewModel: DriveFilesViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    fun openGoogle(file: DriveFileRow) {
        val url = Uri.parse("https://drive.google.com/open").buildUpon()
            .appendQueryParameter("id", file.id).build()
        try { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
        catch (_: ActivityNotFoundException) { viewModel.showMessage("No app can open this Drive file.") }
    }
    BackHandler(enabled = viewModel.canGoUp) { viewModel.goUp() }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Drive") },
            navigationIcon = {
                IconButton(onClick = onNavigateBack ?: onOpenMenu) {
                    if (onNavigateBack == null) Icon(Icons.Default.Menu, "Menu")
                    else Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                }
            },
            actions = { TextButton(onClick = onOpenDeviceFiles) { Text("Device & SSH") } },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(viewModel.personal, { viewModel.selectSource(true) }, { Text("Google") })
                FilterChip(!viewModel.personal, { viewModel.selectSource(false) }, { Text("X-Brain Drive") })
                if (viewModel.personal) TextButton(onClick = onConnectDrive) { Text("Account") }
                else if (!viewModel.hubSignedIn || viewModel.hubNeedsSignIn) TextButton(onClick = onSignInToHub) { Text("Sign in") }
            }
            if (viewModel.personal) DriveActions(viewModel, ::openGoogle)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (viewModel.canGoUp) TextButton(onClick = viewModel::goUp) { Text("Up") }
                Text(viewModel.folderName, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = viewModel::refresh) { Text("Refresh") }
                if (viewModel.canCreate) TextButton(onClick = viewModel::startCreate) { Text("+ New") }
            }
            if (viewModel.loading) CircularProgressIndicator(Modifier.padding(16.dp))
            viewModel.message?.let { Text(it, modifier = Modifier.padding(vertical = 8.dp)) }
            if (!viewModel.loading && viewModel.message == null && viewModel.files.isEmpty()) {
                Text(if (viewModel.search.isBlank()) "No files here yet." else "No matching files.", modifier = Modifier.padding(vertical = 8.dp))
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 20.dp)) {
                items(viewModel.files, key = { it.id }) { file ->
                    Column(Modifier.fillMaxWidth().clickable {
                        if (file.folder) viewModel.openFolder(file)
                        else if (file.canPreview) viewModel.preview(file)
                        else openGoogle(file)
                    }.padding(vertical = 12.dp)) {
                        Text(file.name, style = MaterialTheme.typography.bodyLarge)
                        Text(file.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (viewModel.hasMore && !viewModel.loading) {
                    item { TextButton(onClick = viewModel::loadMore) { Text("Load more") } }
                }
            }
        }
    }
}

data class DriveFileRow(val id: String, val name: String, val folder: Boolean, val google: GoogleDriveFile? = null) {
    val canPreview get() = google?.let { it.isDoc || it.isSheet } == true
    val subtitle get() = listOfNotNull(when {
        folder -> "Folder"
        google?.isSheet == true -> "Google Sheets"
        google?.isDoc == true -> "Google Docs"
        else -> "Open in Drive"
    }, google?.modifiedTime?.take(10)).joinToString("  ·  ")
}

@HiltViewModel
class DriveFilesViewModel @Inject constructor(
    private val hub: VmProjectHubClient,
    private val drive: GoogleDriveClient,
    private val tokens: GoogleWorkspaceTokenProvider,
    preferences: UserPreferencesRepository,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val startsInPersonalDrive = savedState.get<Boolean>(ARG_PERSONAL_DRIVE) == true
    var personal by mutableStateOf(startsInPersonalDrive)
        private set
    var hubSignedIn by mutableStateOf(false)
        private set
    var hubNeedsSignIn by mutableStateOf(false)
        private set
    var files by mutableStateOf<List<DriveFileRow>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    private var folders by mutableStateOf(emptyList<DriveFileRow>())
    var collection by mutableStateOf(DriveCollection.entries.firstOrNull {
        startsInPersonalDrive && it.name == savedState.get<String>("collection")
    } ?: DriveCollection.FILES)
        private set
    var search by mutableStateOf("")
        private set
    val folderName get() = folders.lastOrNull()?.name ?: if (personal) collection.title else "X-Brain Drive"
    private var connected by mutableStateOf(false)
    val canCreate get() = personal && connected && search.isBlank() &&
        (canGoUp || collection == DriveCollection.FILES) && !creating
    var createDialog by mutableStateOf(false)
        private set
    var creating by mutableStateOf(false)
        private set
    var selected by mutableStateOf<DriveFileRow?>(null)
        private set
    var content by mutableStateOf<String?>(null)
        private set
    var previewError by mutableStateOf<String?>(null)
        private set
    private var previewJob: Job? = null
    private var createJob: Job? = null
    private var pendingExport: String? = null
    val canGoUp get() = folders.isNotEmpty()
    private var nextPageToken by mutableStateOf<String?>(null)
    val hasMore get() = nextPageToken != null
    private var load: Job? = null

    init {
        viewModelScope.launch {
            var previousCredentials: Triple<String?, String?, String?>? = null
            preferences.preferences.map {
                Triple(it.hubUserTokenCredentialId, it.googleDriveRefreshTokenCredentialId, it.googleDriveTokenCredentialId)
            }
                .distinctUntilChanged().collect { credentials ->
                    val previous = previousCredentials
                    previousCredentials = credentials
                    if (previous == null && !startsInPersonalDrive) personal = credentials.first == null
                    hubSignedIn = credentials.first != null
                    if (previous?.first != credentials.first) hubNeedsSignIn = false
                    val activeSourceChanged = if (personal) {
                        previous?.second != credentials.second || previous?.third != credentials.third
                    } else {
                        previous?.first != credentials.first
                    }
                    connected = credentials.second != null || credentials.third != null
                    if (previous == null || activeSourceChanged) {
                        resetActions()
                        search = ""
                        folders = emptyList()
                        refresh()
                    }
                }
        }
    }

    fun selectSource(personal: Boolean) {
        if (this.personal == personal) return
        resetActions()
        this.personal = personal
        collection = DriveCollection.FILES
        search = ""
        folders = emptyList()
        refresh()
    }

    fun openFolder(file: DriveFileRow) {
        search = ""
        folders = folders + file
        refresh()
    }

    fun goUp() {
        search = ""
        folders = folders.dropLast(1)
        refresh()
    }

    fun showMessage(text: String) { message = text }

    fun choose(value: DriveCollection) {
        collection = value
        folders = emptyList()
        search = ""
        refresh()
    }

    fun updateSearch(value: String) {
        search = value
        load?.cancel()
        files = emptyList()
        nextPageToken = null
        loading = true
        message = null
        load = viewModelScope.launch {
            delay(350)
            loadPage(null)
        }
    }

    fun startCreate() { if (canCreate) createDialog = true }
    fun closeCreate() { createDialog = false }

    fun create(name: String, sheet: Boolean) {
        if (!canCreate || name.isBlank() || !createDialog) return
        closeCreate()
        val parent = folders.lastOrNull()?.id
        creating = true
        createJob = viewModelScope.launch {
            val response = tokens.withDriveAccess { drive.createItem(it, name, parent, sheet) }
            ensureActive()
            creating = false
            when (response) {
                is VmResult.Failure -> message = response.error.summary
                is VmResult.Success -> {
                    refresh()
                    message = "Created " + response.value.name
                }
            }
        }
    }

    private fun resetActions() {
        closePreview()
        closeCreate()
        createJob?.cancel()
        creating = false
    }

    fun closePreview() {
        previewJob?.cancel()
        selected = null
        content = null
        pendingExport = null
        previewError = null
    }

    fun preview(file: DriveFileRow) {
        val google = file.google ?: return
        closePreview()
        selected = file
        previewJob = viewModelScope.launch {
            val result = tokens.withDriveAccess { drive.exportGoogleDocOrSheet(it, file.id, google.mimeType) }
            ensureActive()
            when (result) {
                is VmResult.Success -> content = result.value
                is VmResult.Failure -> previewError = result.error.summary
            }
        }
    }

    fun prepareExport() { pendingExport = content }

    fun export(uri: Uri?, resolver: ContentResolver) {
        val data = pendingExport ?: return
        pendingExport = null
        if (uri == null) return
        closePreview()
        viewModelScope.launch {
            message = withContext(Dispatchers.IO) {
                try {
                    val stream = resolver.openOutputStream(uri, "wt") ?: return@withContext "Could not open the selected file."
                    stream.bufferedWriter().use { it.write(data) }
                    "Export saved."
                } catch (_: java.io.IOException) {
                    "Could not save this export. Check available storage."
                } catch (_: SecurityException) {
                    "No access to the selected location."
                }
            }
        }
    }

    fun refresh() {
        load?.cancel()
        files = emptyList()
        nextPageToken = null
        loadPage(null)
    }

    fun loadMore() {
        val token = nextPageToken ?: return
        if (!loading) loadPage(token)
    }

    private fun loadPage(pageToken: String?) {
        val personalSource = personal
        val id = folders.lastOrNull()?.id
        message = null
        loading = true
        load = viewModelScope.launch {
            val result = if (personalSource) {
                val filter = collection
                val term = search
                tokens.withDriveAccess { token -> drive.browse(token, filter, id, term, pageToken) }.map { page ->
                    page.files.map { DriveFileRow(it.id, it.name, it.isFolder, it) } to
                        page.nextPageToken?.takeUnless { it.isBlank() || it == pageToken }
                }
            } else hub.listSharedDriveFiles(id, pageToken).map { page ->
                page.files.map { DriveFileRow(it.id, it.name, it.isFolder) } to page.nextPageToken
            }
            ensureActive()
            when (result) {
                is VmResult.Success -> {
                    val (rows, continuation) = result.value
                    val merged = (files + rows).distinctBy { it.id }
                    files = if (personalSource) merged else merged.sortedWith(
                        compareByDescending<DriveFileRow> { it.folder }.thenBy { it.name.lowercase() }
                    )
                    nextPageToken = continuation
                    if (!personalSource) hubNeedsSignIn = false
                }
                is VmResult.Failure -> {
                    message = result.error.summary
                    if (!personalSource && result.error is VmError.Authentication) hubNeedsSignIn = true
                }
            }
            loading = false
        }
    }
}
