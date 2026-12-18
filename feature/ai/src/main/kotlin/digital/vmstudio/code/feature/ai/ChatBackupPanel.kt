package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.connectors.backup.ChatBackupService
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
internal class ChatBackupViewModel @Inject constructor(val service: ChatBackupService) : ViewModel() {
    fun backup() { viewModelScope.launch { service.backup() } }
    fun restore() { viewModelScope.launch { service.restore() } }
}

@Composable
internal fun ChatBackupPanel(onConnectGoogle: () -> Unit, viewModel: ChatBackupViewModel = hiltViewModel()) {
    val backup by viewModel.service.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    var enableConsent by remember { mutableStateOf(false) }
    var restoreConsent by remember { mutableStateOf(false) }
    val email = backup.account
    TextButton(onClick = { open = true }) {
        Text(when {
            backup.busy -> "Drive backup · Working…"
            backup.enabled && backup.lastBackup > 0 -> "Drive backup · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(backup.lastBackup))
            backup.enabled -> "Drive backup · Waiting"
            else -> "Chat backup"
        })
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false; enableConsent = false; restoreConsent = false },
        title = { Text("Chat backup") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (email == null) {
                    Text("Connect Google Workspace to save and restore chat history in your Drive.")
                    Button(onClick = { open = false; onConnectGoogle() }) { Text("Connect Google") }
                } else {
                    Text(email, style = MaterialTheme.typography.titleSmall)
                    Text("Backups are JSON files in X-Codes Chat Backups on your Drive. They include chat text, reasoning and project paths. Your Google account controls access. Copies remain in Drive when you delete a local chat or uninstall X-Codes.",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Attachments and detailed tool execution logs need separate exports. Backups use your Drive account permissions; they have no additional passphrase.",
                        style = MaterialTheme.typography.bodySmall)
                    if (backup.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    backup.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    if (backup.lastBackup > 0) Text(
                        "Last verified upload · " + DateFormat.getDateTimeInstance().format(Date(backup.lastBackup)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (backup.enabled) {
                        Button(onClick = viewModel::backup, enabled = !backup.busy) { Text("Back up now") }
                        TextButton(onClick = { viewModel.service.enable(email, false) }) { Text("Pause automatic backup") }
                    } else {
                        if (enableConsent) {
                            Text("Allow X-Codes to upload your chat history to this account?")
                            Button(onClick = { viewModel.service.enable(email, true); enableConsent = false }, enabled = !backup.busy) { Text("Enable for this account") }
                        } else {
                            Button(onClick = { enableConsent = true }, enabled = !backup.busy) { Text("Enable automatic backup") }
                        }
                    }
                    Text("After reinstalling, connect this Google account here and restore. Recovered chats are separate copies. Reconnect project servers before using agent tools.",
                        style = MaterialTheme.typography.bodySmall)
                    if (restoreConsent) {
                        Text("Restore the latest saved versions as recovered chats?")
                        Button(onClick = { viewModel.restore(); restoreConsent = false }, enabled = !backup.busy) { Text("Restore chats") }
                    } else {
                        OutlinedButton(onClick = { restoreConsent = true }, enabled = !backup.busy) { Text("Restore from Drive") }
                    }
                    backup.folderId?.let { folder ->
                        val handler = androidx.compose.ui.platform.LocalUriHandler.current
                        TextButton(onClick = {
                            runCatching { handler.openUri("https://drive.google.com/drive/folders/" + android.net.Uri.encode(folder)) }
                        }) { Text("Open backup folder") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Done") } },
    )
}
