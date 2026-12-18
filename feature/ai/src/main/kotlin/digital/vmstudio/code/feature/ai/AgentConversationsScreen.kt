package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import digital.vmstudio.code.core.common.format.formatRelativeTime
import digital.vmstudio.code.core.ui.component.VmCard
import digital.vmstudio.code.core.ui.component.VmEmptyState
import digital.vmstudio.code.core.ui.component.VmErrorPanel
import digital.vmstudio.code.core.ui.theme.VmTheme
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem

/**
 * Past agent conversations.
 *
 * Distinct from Projects on purpose: a project is *where* the agent works, a
 * conversation is *what* was asked and what came back. Tapping one reopens its
 * transcript and continues it on the server rather than starting cold.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentConversationsScreen(
    onOpenConversation: (String) -> Unit,
    onNewConversation: () -> Unit,
    onOpenRun: (String) -> Unit = onOpenConversation,
    modifier: Modifier = Modifier,
    onOpenTasks: () -> Unit = {},
    onOpenRunInbox: () -> Unit = {},
    onOpenMenu: (() -> Unit)? = null,
    onNewProjectChat: (String, String) -> Unit,
    onOpenProjects: () -> Unit,
    onOpenServers: () -> Unit,
    onOpenConnectors: () -> Unit,
    onOpenSettings: () -> Unit,
    viewModel: AgentConversationsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val spacing = VmTheme.spacing
    var pending by remember { mutableStateOf<Pair<ConversationSummary, ConversationAction>?>(null) }
    var showWorkspaceMenu by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var targetFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var activeOnly by rememberSaveable { mutableStateOf(false) }
    var collapsed by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val runningCount = state.conversations.count { it.isRunning }
    val targets = state.conversations.map(ConversationSummary::workspaceTarget).distinct()
    val groups = state.conversations.filter { chat ->
        (targetFilter == null || chat.workspaceTarget() == targetFilter) &&
            (!activeOnly || chat.isRunning) &&
            listOfNotNull(chat.title, chat.projectName, chat.workingDirectory, chat.workspaceBranch, chat.serverId?.let(state.serverNames::get))
                .any { it.contains(query.trim(), ignoreCase = true) }
    }.groupBy { Triple(it.workspaceTarget(), it.serverId.orEmpty(), it.workingDirectory.orEmpty()) }

    ConversationActionDialogs(
        pending = pending,
        currentColorHex = pending?.first?.id?.let { state.chatColors[it] },
        onDismiss = { pending = null },
        onRename = viewModel::rename,
        onDelete = viewModel::delete,
        onSetColor = viewModel::updateColor,
    )

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Agent workspace") },
                navigationIcon = {
                    if (onOpenMenu != null) {
                        IconButton(onClick = onOpenMenu) {
                            Icon(Icons.Default.Menu, contentDescription = "Menu")
                        }
                    }
                },
                actions = {
                    androidx.compose.material3.TextButton(onClick = onOpenRunInbox) {
                        Text(if (runningCount > 0) "Agents · $runningCount" else "Agents")
                    }
                    Box {
                        IconButton(onClick = { showWorkspaceMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Workspace options")
                        }
                        DropdownMenu(expanded = showWorkspaceMenu, onDismissRequest = { showWorkspaceMenu = false }) {
                            listOf(
                                "Projects" to onOpenProjects,
                                "Targets" to onOpenServers,
                                "Connectors" to onOpenConnectors,
                                "Settings" to onOpenSettings,
                                "Run history" to onOpenTasks,
                                "Sync chats" to viewModel::syncWithHub,
                            ).forEach { (label, action) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = {
                                    showWorkspaceMenu = false
                                    action()
                                })
                            }
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onNewConversation) {
                Icon(Icons.Default.Add, contentDescription = "New conversation")
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            ChatBackupPanel(onConnectGoogle = onOpenConnectors)
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Find chats or projects") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screenHorizontal),
            )
            LazyRow(
                contentPadding = PaddingValues(horizontal = spacing.screenHorizontal),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                item { FilterChip(selected = targetFilter == null, onClick = { targetFilter = null }, label = { Text("All targets") }) }
                items(targets) { target ->
                    FilterChip(
                        selected = targetFilter == target,
                        onClick = { targetFilter = if (targetFilter == target) null else target },
                        label = { Text(state.serverNames[target] ?: target) },
                    )
                }
            }
            if (runningCount > 0 || activeOnly) {
                FilterChip(
                    selected = activeOnly,
                    onClick = { activeOnly = !activeOnly },
                    label = { Text("Running ($runningCount)") },
                    modifier = Modifier.padding(horizontal = spacing.screenHorizontal),
                )
            }
            state.error?.let { error ->
                VmErrorPanel(
                    error = error,
                    modifier = Modifier.padding(spacing.md),
                )
            }

            when {
                state.isLoading -> CircularProgressIndicator(Modifier.padding(spacing.md))

                state.conversations.isEmpty() -> VmEmptyState(
                    icon = Icons.Default.AutoAwesome,
                    title = "No conversations yet",
                    description = "Start a chat or choose a project to give the agent a workspace.",
                    actionLabel = "Start one",
                    onAction = onNewConversation,
                )

                groups.isEmpty() -> Text("No matching chats", modifier = Modifier.padding(spacing.md))

                else -> LazyColumn(
                    contentPadding = PaddingValues(
                        start = spacing.screenHorizontal,
                        top = spacing.md,
                        end = spacing.screenHorizontal,
                        bottom = 88.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(spacing.sm),
                ) {
                    groups.forEach { (group, chats) ->
                        val (target, hostId, path) = group
                        val groupId = "${target.length}:$target${hostId.length}:$hostId$path"
                        val title = chats.first().projectName ?: path.trimEnd('/').substringAfterLast('/').ifBlank { "General chat" }
                        val targetName = state.serverNames[hostId] ?: target
                        val activeCount = chats.count { it.isRunning }
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = {
                                        collapsed = ArrayList(if (groupId in collapsed) collapsed - groupId else collapsed + groupId)
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Column {
                                        Text("${if (groupId in collapsed) "+" else "−"} $title · ${chats.size}")
                                        if (targetName != "General") {
                                            Text(listOfNotNull(targetName, activeCount.takeIf { it > 0 }?.let { "$it active" }).joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                                val serverId = chats.first().serverId
                                if (path.isNotBlank() && serverId != null) {
                                    IconButton(onClick = { onNewProjectChat(serverId, path) }) {
                                        Icon(Icons.Default.Add, contentDescription = "New chat in $title")
                                    }
                                }
                            }
                        }
                        if (groupId !in collapsed) {
                            items(chats, key = { it.id }) { conversation ->
                                ConversationRow(
                                    conversation = conversation,
                                    colorHex = state.chatColors[conversation.id],
                                    onOpen = { onOpenConversation(conversation.id) },
                                    onOpenRun = { onOpenRun(conversation.id) },
                                    onAction = { action -> pending = conversation to action },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ConversationSummary.workspaceTarget(): String = when {
    workingDirectory.orEmpty().startsWith("/github/") -> "GitHub"
    workingDirectory.orEmpty().startsWith("/vmhub/") -> "Project Hub"
    serverId.isNullOrBlank() -> "General"
    RemoteFileSystem.isLocalServer(serverId) -> "On-device"
    else -> serverId
}

@Composable
private fun ConversationRow(
    conversation: ConversationSummary,
    colorHex: String?,
    onOpen: () -> Unit,
    onOpenRun: () -> Unit,
    onAction: (ConversationAction) -> Unit,
) {
    val spacing = VmTheme.spacing
    var menuOpen by remember { mutableStateOf(false) }
    val accentColor = remember(colorHex) {
        digital.vmstudio.code.core.ui.theme.VmColorPalette.tryParseHexOrNull(colorHex)
    }

    VmCard(modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.sm),
        ) {
            if (accentColor != null) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(accentColor, CircleShape),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = conversation.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                conversation.workingDirectory?.let { directory ->
                    Text(
                        text = listOfNotNull(directory, conversation.workspaceBranch).joinToString(" · "),
                        style = VmTheme.code.mono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }

                Row(
                    modifier = Modifier.padding(top = spacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(formatRelativeTime(conversation.updatedAtMillis), style = MaterialTheme.typography.labelSmall)
                }
            }

            conversation.runStatus?.let { status ->
                TextButton(onClick = onOpenRun) { Text(status) }
            }

            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Change chat color, rename, or delete",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
                ConversationMenu(expanded = menuOpen, onDismiss = { menuOpen = false }, onAction = onAction)
            }
        }
    }
}
