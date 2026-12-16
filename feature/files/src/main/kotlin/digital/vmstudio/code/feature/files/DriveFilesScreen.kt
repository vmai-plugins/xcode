package digital.vmstudio.code.feature.files

import android.content.ActivityNotFoundException
import android.content.Intent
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
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Drive Files") },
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(viewModel.personal, { viewModel.selectSource(personal = true) }, { Text("My Drive") })
                FilterChip(!viewModel.personal, { viewModel.selectSource(personal = false) }, { Text("X-Brain Drive") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (viewModel.canGoUp) TextButton(onClick = viewModel::goUp) { Text("Up") }
                TextButton(onClick = viewModel::refresh) { Text("Refresh") }
                if (viewModel.personal) TextButton(onClick = onConnectDrive) { Text("Google account") }
                else if (!viewModel.hubSignedIn || viewModel.hubNeedsSignIn) TextButton(onClick = onSignInToHub) { Text("Sign in to X-Brain") }
            }
            Text(viewModel.folderName, style = MaterialTheme.typography.titleMedium)
            if (viewModel.loading) CircularProgressIndicator(Modifier.padding(16.dp))
            viewModel.message?.let { Text(it, modifier = Modifier.padding(vertical = 8.dp)) }
            if (!viewModel.loading && viewModel.message == null && viewModel.files.isEmpty()) {
                Text("No files in this folder.", modifier = Modifier.padding(vertical = 8.dp))
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 20.dp)) {
                items(viewModel.files, key = { it.id }) { file ->
                    Column(Modifier.fillMaxWidth().clickable {
                        if (file.folder) viewModel.openFolder(file)
                        else {
                            val url = Uri.parse("https://drive.google.com/open").buildUpon()
                                .appendQueryParameter("id", file.id).build()
                            try { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                            catch (_: ActivityNotFoundException) { viewModel.showMessage("No app can open this Drive file.") }
                        }
                    }.padding(vertical = 12.dp)) {
                        Text(file.name, style = MaterialTheme.typography.bodyLarge)
                        Text(if (file.folder) "Folder" else "Open in Google Drive", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (viewModel.hasMore && !viewModel.loading) {
                    item { TextButton(onClick = viewModel::loadMore) { Text("Load more") } }
                }
            }
        }
    }
}

data class DriveFileRow(val id: String, val name: String, val folder: Boolean)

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
    val folderName get() = folders.lastOrNull()?.name ?: if (personal) "My Drive" else "X-Brain Drive"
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
                    if (previous == null || activeSourceChanged) {
                        folders = emptyList()
                        refresh()
                    }
                }
        }
    }

    fun selectSource(personal: Boolean) {
        if (this.personal == personal) return
        this.personal = personal
        folders = emptyList()
        refresh()
    }

    fun openFolder(file: DriveFileRow) {
        folders = folders + file
        refresh()
    }

    fun goUp() {
        folders = folders.dropLast(1)
        refresh()
    }

    fun showMessage(text: String) { message = text }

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
                tokens.withDriveAccess { token -> drive.listFolderPage(token, id, pageToken) }.map { page ->
                    page.files.map { DriveFileRow(it.id, it.name, it.isFolder) } to
                        page.nextPageToken?.takeUnless { it.isBlank() || it == pageToken }
                }
            } else hub.listSharedDriveFiles(id, pageToken).map { page ->
                page.files.map { DriveFileRow(it.id, it.name, it.isFolder) } to page.nextPageToken
            }
            ensureActive()
            when (result) {
                is VmResult.Success -> {
                    val (rows, continuation) = result.value
                    files = (files + rows).distinctBy { it.id }
                        .sortedWith(compareByDescending<DriveFileRow> { it.folder }.thenBy { it.name.lowercase() })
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
