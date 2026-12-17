package digital.vmstudio.code.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import digital.vmstudio.code.core.ssh.connection.SshConnectionState

@Composable
internal fun MyPcScreen(
    onAddPc: () -> Unit,
    onConnection: (String) -> Unit,
    onOpenChat: (String) -> Unit,
    onProjectChat: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MyPcViewModel = hiltViewModel(),
) {
    val servers by viewModel.servers.collectAsStateWithLifecycle(emptyList())
    val states by viewModel.connections.collectAsStateWithLifecycle()
    val pending by viewModel.pendingKeys.collectAsStateWithLifecycle()
    val scan by viewModel.scan.collectAsStateWithLifecycle()
    val runs by viewModel.runs.collectAsStateWithLifecycle()
    val agents by viewModel.agents.collectAsStateWithLifecycle(emptyList())
    val owner = LocalLifecycleOwner.current
    val choices = servers.filter { it.looksLikePc() }.sortedByDescending { it.looksLikeMsi() }
    var selection by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val server = choices.firstOrNull { it.id == selection } ?: choices.firstOrNull()
    val current = scan?.takeIf { it.serverId == server?.id }
    val workspace = current?.workspace
    val status = states[server?.id]
    val run = runs[server?.id]
    val refreshing = current != null && workspace == null && current.error == null
    var confirm by remember(server?.id) { mutableStateOf<PcProject?>(null) }

    LaunchedEffect(server?.id) {
        if (server != null) viewModel.refresh(server)
    }
    LaunchedEffect(owner, server?.id) {
        if (server != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.watchProcesses(server)
        }
    }
    confirm?.let { project ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Build on ${workspace?.name ?: server?.name.orEmpty()}?") },
            text = { Text("${project.build?.label.orEmpty()}\n${project.path}") },
            confirmButton = {
                Button(onClick = {
                    if (server != null && status?.isConnected == true) viewModel.build(server, project)
                    confirm = null
                }) { Text("Run build") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("connection") {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(workspace?.name ?: server?.name ?: "Connect a Windows PC", style = MaterialTheme.typography.headlineSmall)
                    if (server == null) {
                        Text("Add MSI using its Tailscale host and your Windows SSH account.")
                        Button(onClick = onAddPc) { Text("Add Windows PC") }
                    } else {
                        Text(server.displayTarget, style = MaterialTheme.typography.bodyMedium)
                        Text(when {
                            pending.containsKey(server.id) -> "SSH host key needs review"
                            status is SshConnectionState.Connecting -> "Connecting"
                            status is SshConnectionState.Reconnecting -> "Reconnecting"
                            status is SshConnectionState.Failed -> "Connection failed"
                            status?.isConnected == true && refreshing -> "Connected · scanning D:\\Dev"
                            status?.isConnected == true -> "Connected"
                            else -> "Disconnected"
                        }, style = MaterialTheme.typography.labelLarge)
                        current?.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { viewModel.refresh(server) }, enabled = !refreshing) { Text("Refresh") }
                            TextButton(onClick = { onConnection(server.id) }) { Text("Connection details") }
                        }
                        Box {
                            TextButton(onClick = { expanded = true }) { Text("Choose PC") }
                            DropdownMenu(expanded, { expanded = false }) {
                                choices.forEach { pc ->
                                    DropdownMenuItem(text = { Text(pc.name) }, onClick = { selection = pc.id; expanded = false })
                                }
                                DropdownMenuItem(text = { Text("Add Windows PC") }, onClick = { expanded = false; onAddPc() })
                            }
                        }
                        if (refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }

        if (server != null) {
            item("agents") {
                val active = agents.filter { it.first.serverId == server.id }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Agent activity", style = MaterialTheme.typography.titleLarge)
                    if (active.isEmpty()) Text("No active X-Codes chats on this PC.")
                    active.forEach { (chat, phase) ->
                        TextButton(onClick = { onOpenChat(chat.id) }) { Text("${chat.title} · $phase") }
                    }
                    if (status?.isConnected == true && workspace != null) {
                        Text("PC processes · " + workspace.processes.joinToString().ifEmpty { "No supported agent processes detected" },
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (run != null) item("build") {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(run.project.name + " · " + run.status, style = MaterialTheme.typography.titleMedium)
                        if (run.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (run.log.isNotBlank()) SelectionContainer {
                            Text(run.log.lineSequence().filter(String::isNotBlank).toList().takeLast(16).joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
            item("projects-header") {
                Text("Projects in D:\\Dev", style = MaterialTheme.typography.titleLarge)
                if (workspace?.projects?.isEmpty() == true) Text("No projects found in the first two folder levels.")
            }
            items(workspace?.projects.orEmpty(), key = PcProject::path) { project ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text(project.name, style = MaterialTheme.typography.titleMedium)
                        Text(project.kind + " · " + project.path, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { onProjectChat(server.id, project.path) }) { Text("Open chat") }
                        project.build?.let { recipe ->
                            OutlinedButton(
                                onClick = { confirm = project },
                                enabled = run?.running != true && status?.isConnected == true && !server.isProduction,
                            ) { Text(recipe.label) }
                        }
                    }
                }
            }
        }
    }
}
