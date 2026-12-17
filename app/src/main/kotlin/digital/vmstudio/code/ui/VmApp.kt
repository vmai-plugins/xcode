package digital.vmstudio.code.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import digital.vmstudio.code.crash.CrashReportDialog
import digital.vmstudio.code.feature.ai.AgentConversationsUiState
import digital.vmstudio.code.feature.ai.AgentConversationsViewModel
import digital.vmstudio.code.feature.ai.ConversationAction
import digital.vmstudio.code.feature.ai.ConversationActionDialogs
import digital.vmstudio.code.feature.ai.ConversationMenu
import digital.vmstudio.code.feature.ai.ConversationSummary
import digital.vmstudio.code.feature.ai.ConversationWorkspace
import digital.vmstudio.code.navigation.VmDestination
import digital.vmstudio.code.navigation.VmNavHost
import digital.vmstudio.code.navigation.navigateToNewChat
import kotlinx.coroutines.launch

private enum class DrawerChatFilter(val label: String) {
    ALL("All chats"),
    ACTIVE("Active"),
    LOCAL("Local"),
    REMOTE("Remote"),
}

@Composable
fun VmApp(
    isOnline: Boolean,
    modifier: Modifier = Modifier,
    hasCompletedOnboarding: Boolean = true,
    navController: NavHostController = rememberNavController(),
    conversationsViewModel: AgentConversationsViewModel = hiltViewModel(),
    appViewModel: VmAppViewModel = hiltViewModel(),
) {
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val currentConversationId = backStackEntry?.arguments
        ?.getString(VmDestination.AgentConversation.ARG_CONVERSATION_ID)

    val conversations by conversationsViewModel.uiState.collectAsStateWithLifecycle()

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var pendingChatAction by remember {
        mutableStateOf<Pair<ConversationSummary, ConversationAction>?>(null)
    }
    var chatMenuFor by remember { mutableStateOf<String?>(null) }

    ConversationActionDialogs(
        pending = pendingChatAction,
        onDismiss = { pendingChatAction = null },
        onRename = conversationsViewModel::rename,
        onDelete = { id ->
            conversationsViewModel.delete(id)
            if (id == currentConversationId) navigateToNewChat(navController)
        },
    )

    val drawerAvailable = currentRoute in VmDestination.DRAWER_ROUTES

    fun closeDrawerAndRun(action: () -> Unit) {
        action()
        scope.launch {
            drawerState.close()
        }
    }

    fun switchToChat(conversationId: String) {
        if (conversationId == currentConversationId) return
        navController.navigate(VmDestination.AgentConversation.routeFor(conversationId)) {
            val activeChat = currentRoute?.takeIf(VmDestination::isChatRoute)
                ?: VmDestination.AgentConversation.ROUTE_PATTERN
            popUpTo(activeChat) {
                inclusive = true
            }
            launchSingleTop = true
        }
    }

    fun openTopLevel(destination: VmDestination) {
        closeDrawerAndRun {
            navController.navigate(destination.route) {
                popUpTo(destination.route) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isTabletOrDex = maxWidth >= 840.dp

            if (isTabletOrDex) {
                // Adaptive Dual-Pane layout for Tablets, Foldables and Samsung DeX Mode
                PermanentNavigationDrawer(
                    drawerContent = {
                        PermanentDrawerSheet(modifier = Modifier.width(320.dp)) {
                            VmDrawerContent(
                                currentRoute = currentRoute,
                                currentConversationId = currentConversationId,
                                conversations = conversations,
                                chatMenuFor = chatMenuFor,
                                onChatMenuClick = { chatMenuFor = it },
                                onChatMenuDismiss = { chatMenuFor = null },
                                onChatAction = { pendingChatAction = it },
                                onNewChat = { navigateToNewChat(navController) },
                                onSelectChat = { id -> switchToChat(id) },
                                onNavigate = { openTopLevel(it) },
                            )
                        }
                    },
                ) {
                    AppMainContent(
                        navController = navController,
                        isOnline = isOnline,
                        onOpenMenu = { scope.launch { drawerState.open() } },
                        hasCompletedOnboarding = hasCompletedOnboarding,
                        appViewModel = appViewModel,
                    )
                }
            } else {
                // Phone single-column layout with Slide-Out Navigation Drawer
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = drawerAvailable,
                    drawerContent = {
                        ModalDrawerSheet {
                            VmDrawerContent(
                                currentRoute = currentRoute,
                                currentConversationId = currentConversationId,
                                conversations = conversations,
                                chatMenuFor = chatMenuFor,
                                onChatMenuClick = { chatMenuFor = it },
                                onChatMenuDismiss = { chatMenuFor = null },
                                onChatAction = { pendingChatAction = it },
                                onNewChat = { closeDrawerAndRun { navigateToNewChat(navController) } },
                                onSelectChat = { id -> closeDrawerAndRun { switchToChat(id) } },
                                onNavigate = { openTopLevel(it) },
                            )
                        }
                    },
                ) {
                    AppMainContent(
                        navController = navController,
                        isOnline = isOnline,
                        onOpenMenu = { scope.launch { drawerState.open() } },
                        hasCompletedOnboarding = hasCompletedOnboarding,
                        appViewModel = appViewModel,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppMainContent(
    navController: NavHostController,
    isOnline: Boolean,
    onOpenMenu: () -> Unit,
    hasCompletedOnboarding: Boolean,
    appViewModel: VmAppViewModel,
) {
    Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
        Box(modifier = Modifier.padding(padding).consumeWindowInsets(padding)) {
            VmNavHost(
                navController = navController,
                isOnline = isOnline,
                onOpenMenu = onOpenMenu,
                hasCompletedOnboarding = hasCompletedOnboarding,
                onFinishOnboarding = appViewModel::completeOnboarding,
            )

            CommandApprovalHost()
            FileEditApprovalHost()
            CrashReportDialog()
        }
    }
}

@Composable
private fun DrawerWorkspaceHeader(
    onNewChat: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 16.dp, top = 26.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text(
                text = "X-Codes",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Autonomous Coding Agent",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }

        FilledTonalButton(
            onClick = onNewChat,
            shape = RoundedCornerShape(16.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("New Chat", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ColumnScope.VmDrawerContent(
    currentRoute: String?,
    currentConversationId: String?,
    conversations: AgentConversationsUiState,
    chatMenuFor: String?,
    onChatMenuClick: (String) -> Unit,
    onChatMenuDismiss: () -> Unit,
    onChatAction: (Pair<ConversationSummary, ConversationAction>) -> Unit,
    onNewChat: () -> Unit,
    onSelectChat: (String) -> Unit,
    onNavigate: (VmDestination) -> Unit,
) {
    DrawerWorkspaceHeader(onNewChat = onNewChat)
    DrawerQuickHubRow(currentRoute = currentRoute, onNavigate = onNavigate)
    DrawerNavigationItems(
        currentConversationId = currentConversationId,
        conversations = conversations,
        chatMenuFor = chatMenuFor,
        onChatMenuClick = onChatMenuClick,
        onChatMenuDismiss = onChatMenuDismiss,
        onChatAction = onChatAction,
        onSelectChat = onSelectChat,
        onNavigate = onNavigate,
    )
}

@Composable
private fun DrawerQuickHubRow(
    currentRoute: String?,
    onNavigate: (VmDestination) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DrawerHubPill(
            label = "Phone/VPS",
            icon = Icons.Default.Dns,
            selected = currentRoute == VmDestination.Servers.route,
            onClick = { onNavigate(VmDestination.Servers) },
            modifier = Modifier.weight(1f),
        )
        DrawerHubPill(
            label = "Projects",
            icon = Icons.Default.Folder,
            selected = currentRoute == VmDestination.Projects.route,
            onClick = { onNavigate(VmDestination.Projects) },
            modifier = Modifier.weight(1f),
        )
        DrawerHubPill(
            label = "Files",
            icon = Icons.Default.FolderOpen,
            selected = currentRoute == VmDestination.Files.route,
            onClick = { onNavigate(VmDestination.Files) },
            modifier = Modifier.weight(1f),
        )
        DrawerHubPill(
            label = "MCP",
            icon = Icons.Default.Extension,
            selected = currentRoute == VmDestination.Connectors.route,
            onClick = { onNavigate(VmDestination.Connectors) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DrawerHubPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ColumnScope.DrawerNavigationItems(
    currentConversationId: String?,
    conversations: AgentConversationsUiState,
    chatMenuFor: String?,
    onChatMenuClick: (String) -> Unit,
    onChatMenuDismiss: () -> Unit,
    onChatAction: (Pair<ConversationSummary, ConversationAction>) -> Unit,
    onSelectChat: (String) -> Unit,
    onNavigate: (VmDestination) -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var chatFilter by remember { mutableStateOf(DrawerChatFilter.ALL) }
    var collapsedWorkspaces by remember { mutableStateOf(emptySet<ConversationWorkspace>()) }

    // Search bar for conversations
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = "Search",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            BasicTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.weight(1f),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                singleLine = true,
                decorationBox = { innerTextField ->
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "Search conversations…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    }
                    innerTextField()
                },
            )
            if (searchQuery.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Clear",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(16.dp)
                        .clickable { searchQuery = "" },
                )
            }
        }
    }

    if (conversations.conversations.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DrawerChatFilter.entries.forEach { filter ->
                FilterChip(
                    selected = chatFilter == filter,
                    onClick = { chatFilter = filter },
                    label = { Text(filter.label) },
                )
            }
        }
    }

    val filteredChats = remember(conversations.conversations, chatFilter, searchQuery) {
        val query = searchQuery.trim()
        conversations.conversations.filter { chat ->
            val matchesTarget = when (chatFilter) {
                DrawerChatFilter.ALL -> true
                DrawerChatFilter.ACTIVE -> chat.isActive
                DrawerChatFilter.LOCAL -> !chat.isRemoteWorkspace
                DrawerChatFilter.REMOTE -> chat.isRemoteWorkspace
            }
            matchesTarget && (
                chat.title.contains(query, ignoreCase = true) ||
                    chat.workspace?.name?.contains(query, ignoreCase = true) == true ||
                    chat.workingDirectory?.contains(query, ignoreCase = true) == true
                )
        }.sortedWith(compareByDescending<ConversationSummary> { it.isActive }.thenByDescending { it.updatedAtMillis })
    }

    val groupedChats = remember(filteredChats) { filteredChats.groupBy { it.workspace } }

    if (filteredChats.isEmpty()) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (searchQuery.isNotBlank() || chatFilter != DrawerChatFilter.ALL) "No chats match these filters."
                else "No conversations yet.\nTap 'New Chat' above to begin.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                textAlign = TextAlign.Center,
            )
        }
    } else {
        LazyColumn(modifier = Modifier.weight(1f)) {
            groupedChats.keys.sortedBy { it == null }.forEach { workspace ->
                val chatsInGroup = groupedChats.getValue(workspace)
                if (workspace == null) {
                    item(key = "unfiled-chats") {
                        Text(
                            text = "Unfiled chats",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp),
                        )
                    }
                } else {
                    item(key = "workspace:${workspace.serverId}:${workspace.path}") {
                        WorkspaceChatHeader(
                            workspace = workspace,
                            activeCount = chatsInGroup.count { it.isActive },
                            expanded = workspace !in collapsedWorkspaces || searchQuery.isNotBlank(),
                            onToggle = {
                                collapsedWorkspaces = if (workspace in collapsedWorkspaces) {
                                    collapsedWorkspaces - workspace
                                } else {
                                    collapsedWorkspaces + workspace
                                }
                            },
                            onNewChat = { onNavigate(VmDestination.ServerAgent(workspace.serverId, workspace.path)) },
                        )
                    }
                }
                if (workspace !in collapsedWorkspaces || searchQuery.isNotBlank()) {
                    items(chatsInGroup, key = { it.id }) { chat ->
                        val isSelected = chat.id == currentConversationId
                        NavigationDrawerItem(
                            label = {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = chat.title.ifBlank { "Untitled chat" },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                    )
                                    if (chat.queuedCount > 0) {
                                        Text(
                                            text = "${chat.queuedCount} queued",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            icon = {
                                if (chat.isRunning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp).semantics { contentDescription = "Running" },
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    Icon(
                                        Icons.Default.ChatBubbleOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            },
                            selected = isSelected,
                            shape = RoundedCornerShape(12.dp),
                            colors = NavigationDrawerItemDefaults.colors(
                                selectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                unselectedContainerColor = Color.Transparent,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            ),
                            badge = {
                                Box {
                                    IconButton(
                                        onClick = { onChatMenuClick(chat.id) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.MoreVert,
                                            contentDescription = "Rename or delete chat",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    ConversationMenu(
                                        expanded = chatMenuFor == chat.id,
                                        onDismiss = onChatMenuDismiss,
                                        onAction = { action -> onChatAction(chat to action) },
                                    )
                                }
                            },
                            onClick = { onSelectChat(chat.id) },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }

    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
    )

    // Bottom Settings & Hub Tile (1-tap access to Settings where Servers, Connectors, Projects, Appearance reside)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { onNavigate(VmDestination.Settings) },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFE07A5F)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "XC",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = Color.White,
                    )
                }
                Column {
                    Text(
                        text = "Settings & Hub",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Servers, Connectors, AI Models",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
            }
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "Settings",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun WorkspaceChatHeader(
    workspace: ConversationWorkspace,
    activeCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    onNewChat: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                .clickable(onClickLabel = if (expanded) "Collapse workspace" else "Expand workspace", onClick = onToggle)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f)) {
                Text(workspace.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (activeCount > 0) {
                    Text(
                        text = "$activeCount active",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        }
        IconButton(onClick = onNewChat) {
            Icon(Icons.Default.Add, contentDescription = "New chat in ${workspace.name}")
        }
    }
}
