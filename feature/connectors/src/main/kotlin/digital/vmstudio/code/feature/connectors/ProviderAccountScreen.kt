package digital.vmstudio.code.feature.connectors

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.connectors.ConnectorStatus
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import digital.vmstudio.code.core.ui.theme.VmTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderAccountScreen(
    isGitHub: Boolean,
    state: ConnectorDetailUiState,
    onNavigateBack: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onBrowseGoogle: (String) -> Unit,
    viewModel: ConnectorDetailViewModel,
    modifier: Modifier = Modifier,
) {
    val name = if (isGitHub) "GitHub" else "Google Workspace"
    val identity = if (isGitHub) state.fieldValues["username"]?.let { "@$it" } else state.fieldValues["email"]
    val connected = state.accountConfigured
    val authorizing = state.status == ConnectorStatus.CONNECTING
    val busy = state.isConfiguring || state.isTesting
    val verified = connected && state.testResult?.success == true
    val error = listOfNotNull(state.error, state.authorizationError, state.testResult?.error, state.configResult?.error)
        .firstOrNull()
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val openBrowser: (String) -> Unit = { url ->
        openOAuthBrowser(context, url, viewModel::cancelAuthorization)
    }
    val consent = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            viewModel.connectGoogle(data) { viewModel.cancelAuthorization("Google still needs permission. Try again.") }
        } else viewModel.cancelAuthorization()
    }
    val connectGoogle = {
        viewModel.connectGoogle { intent ->
            consent.launch(androidx.activity.result.IntentSenderRequest.Builder(intent).build())
        }
    }
    var confirmDisconnect by rememberSaveable { mutableStateOf(false) }
    var requestedCollection by rememberSaveable { mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(connected, authorizing, error) {
        if (!isGitHub && !authorizing && connected && error == null) {
            requestedCollection?.let { collection ->
                requestedCollection = null
                onBrowseGoogle(collection)
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(name) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets)
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ) {
                            Icon(
                                imageVector = if (isGitHub) Icons.Default.Code else Icons.Default.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.padding(11.dp).size(26.dp),
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                when {
                                    authorizing -> "Signing in"
                                    verified -> "Access verified"
                                    connected -> "Signed in"
                                    else -> if (isGitHub) "Connect your account" else "Connect Google Drive"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (connected && !identity.isNullOrBlank()) {
                                Text(identity, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (!connected && !authorizing) {
                        Text(
                            if (isGitHub) "Access your repositories, branches, and GitHub Actions."
                            else "Find project files, preview documents and save spreadsheets to your phone.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (authorizing) {
                        Text(
                            state.authorizationMessage ?: "Starting browser sign-in…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        state.githubPendingCode?.let { code ->
                            Text(code, style = VmTheme.code.mono, fontWeight = FontWeight.Bold)
                            TextButton(onClick = { clipboard.setText(AnnotatedString(code)) }) {
                                Text("Copy code")
                            }
                        }
                        state.githubVerificationUrl?.let { url ->
                            OutlinedButton(onClick = { openBrowser(url) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Open browser")
                            }
                        }
                        if (state.githubVerificationUrl != null || isGitHub && state.authorizationMessage == "Opening GitHub sign-in…") {
                            TextButton(onClick = { viewModel.cancelAuthorization() }) { Text("Cancel sign-in") }
                        }
                    } else if (connected) {
                        Button(
                            onClick = { if (isGitHub) onOpenWorkspace() else onBrowseGoogle("FILES") },
                            enabled = !state.isConfiguring,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (isGitHub) "Browse repositories" else "Open My Drive", Modifier.weight(1f))
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                        }
                        OutlinedButton(
                            onClick = viewModel::testConnection,
                            enabled = !busy && state.connectorId != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (state.isTesting) "Checking access…" else "Check access")
                        }
                    } else {
                        Button(
                            onClick = { if (isGitHub) viewModel.startOneClickOAuth(openBrowser) else { requestedCollection = null; connectGoogle() } },
                            enabled = !busy && state.connectorId != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (isGitHub) "Continue with GitHub" else "Continue with Google")
                        }
                    }
                }
            }

            if (error != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(error, style = MaterialTheme.typography.bodyMedium)
                        if (!isGitHub && !authorizing) {
                            TextButton(onClick = { viewModel.startOneClickOAuth(openBrowser) }, enabled = !busy) {
                                Text("Try browser sign-in")
                            }
                        }
                    }
                }
            } else if (verified) {
                state.testResult?.message?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = VmTheme.colors.connected)
                }
            }
            if (!isGitHub && !authorizing) {
                WorkspaceShortcuts(connected, !busy && state.connectorId != null) { collection ->
                    if (connected) onBrowseGoogle(collection)
                    else { requestedCollection = collection; connectGoogle() }
                }
            }
            if (connected && !authorizing) {
                Row {
                    if (!isGitHub) TextButton(onClick = connectGoogle, enabled = !busy) { Text("Reconnect Google") }
                    TextButton(onClick = { confirmDisconnect = true }, enabled = !busy) { Text("Disconnect") }
                }
            }
        }
    }

    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text("Disconnect $name?") },
            text = { Text("You can sign in again to restore access from X-Codes.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisconnect = false
                    viewModel.disconnect()
                }) { Text("Disconnect") }
            },
            dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text("Cancel") } },
        )
    }
}
