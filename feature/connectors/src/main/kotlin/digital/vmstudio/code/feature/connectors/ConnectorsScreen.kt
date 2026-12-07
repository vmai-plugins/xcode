package digital.vmstudio.code.feature.connectors

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import digital.vmstudio.code.core.common.format.formatByteSize
import digital.vmstudio.code.core.ui.component.VmButton
import digital.vmstudio.code.core.ui.component.VmButtonStyle
import digital.vmstudio.code.core.ui.component.VmSecretField
import digital.vmstudio.code.core.ui.component.VmStatus
import digital.vmstudio.code.core.ui.theme.VmTheme
import digital.vmstudio.code.core.ai.mcp.CuratedConnector
import digital.vmstudio.code.core.ai.mcp.CuratedConnectorsCatalog
import digital.vmstudio.code.core.ai.mcp.McpServerConfig
import digital.vmstudio.code.core.ai.mcp.McpToolDefinition

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectorsScreen(
    onNavigateBack: () -> Unit,
    onOpenServers: () -> Unit,
    onOpenGitHubSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ConnectorsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val spacing = VmTheme.spacing
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current

    // Expanded card states
    var githubExpanded by remember { mutableStateOf(false) }
    var githubTokenDraft by remember { mutableStateOf("") }

    var sheetsExpanded by remember { mutableStateOf(false) }
    var sheetsTokenDraft by remember { mutableStateOf("") }
    var sheetsIdDraft by remember { mutableStateOf("") }
    var sheetsRangeDraft by remember { mutableStateOf("Sheet1!A1:E5") }

    var gmailExpanded by remember { mutableStateOf(false) }
    var playstoreExpanded by remember { mutableStateOf(false) }

    var driveExpanded by remember { mutableStateOf(false) }
    var driveTokenDraft by remember { mutableStateOf("") }

    var hubExpanded by remember { mutableStateOf(false) }
    var heroAdvancedExpanded by remember { mutableStateOf(false) }
    var hubCustomServerExpanded by remember { mutableStateOf(false) }
    var hubKeyDraft by remember { mutableStateOf("") }
    var hubBaseUrlDraft by remember(state.hubBaseUrl) {
        mutableStateOf(if (state.hubBaseUrl.isNotBlank()) state.hubBaseUrl else "https://vmstudio.digital")
    }

    var aiExpanded by remember { mutableStateOf(false) }
    var aiCustomKeyExpanded by remember { mutableStateOf(false) }
    var aiKeyDraft by remember { mutableStateOf("") }

    var evolutionExpanded by remember { mutableStateOf(false) }
    var evolutionBaseUrlDraft by remember(state.evolutionApiBaseUrl) { mutableStateOf(state.evolutionApiBaseUrl) }
    var evolutionInstanceDraft by remember(state.evolutionApiInstance) { mutableStateOf(state.evolutionApiInstance) }
    var evolutionApiKeyDraft by remember(state.savedEvolutionApiKey) { mutableStateOf(state.savedEvolutionApiKey.orEmpty()) }
    var evolutionRecipientDraft by remember(state.evolutionApiRecipientNumber) { mutableStateOf(state.evolutionApiRecipientNumber) }
    var evolutionNotificationsDraft by remember(state.evolutionApiNotificationsEnabled) { mutableStateOf(state.evolutionApiNotificationsEnabled) }

    var mcpExpanded by remember { mutableStateOf(false) }
    var mcpNameDraft by remember { mutableStateOf("") }
    var mcpUrlDraft by remember { mutableStateOf("") }
    var mcpApiKeyDraft by remember { mutableStateOf("") }
    var mcpTypeDraft by remember { mutableStateOf("HTTP") }
    var mcpProjectPathDraft by remember { mutableStateOf("") }
    var mcpIsAddingCustom by remember { mutableStateOf(false) }
    var mcpIsAddingWp by remember { mutableStateOf(false) }
    var wpUrlDraft by remember { mutableStateOf("") }
    var wpKeyDraft by remember { mutableStateOf("") }
    var wpProjectPathDraft by remember { mutableStateOf("") }
    var curatedDialogConnector by remember { mutableStateOf<CuratedConnector?>(null) }
    var curatedApiKeyDraft by remember { mutableStateOf("") }
    var curatedEndpointDraft by remember { mutableStateOf("") }
    var editingMcpServer by remember { mutableStateOf<McpServerConfig?>(null) }

    LaunchedEffect(state.savedDriveToken) {
        state.savedDriveToken?.let { if (driveTokenDraft.isBlank()) driveTokenDraft = it }
    }
    LaunchedEffect(state.savedSheetsToken, state.savedSpreadsheetId) {
        state.savedSheetsToken?.let { if (sheetsTokenDraft.isBlank()) sheetsTokenDraft = it }
        state.savedSpreadsheetId?.let { if (sheetsIdDraft.isBlank()) sheetsIdDraft = it }
    }

    val openUrl = { url: String ->
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "No web browser found to open link.", Toast.LENGTH_SHORT).show()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Connectors & Integrations", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Cloud, Git VCS, Google Workspace & AI Providers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        viewModel.testAiGateway()
                        viewModel.testGitHub()
                        viewModel.refreshProjectHubStatus()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh all connectors")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                horizontal = spacing.screenHorizontal,
                vertical = spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            // Category Filter Chips
            item(key = "category-filters") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConnectorFilterChip(
                        label = "All Integrations",
                        selected = state.selectedFilter == ConnectorFilter.ALL,
                        onClick = { viewModel.selectFilter(ConnectorFilter.ALL) },
                    )
                    ConnectorFilterChip(
                        label = "Git & VCS",
                        selected = state.selectedFilter == ConnectorFilter.GIT_VCS,
                        onClick = { viewModel.selectFilter(ConnectorFilter.GIT_VCS) },
                    )
                    ConnectorFilterChip(
                        label = "Cloud & Servers",
                        selected = state.selectedFilter == ConnectorFilter.CLOUD_SERVERS,
                        onClick = { viewModel.selectFilter(ConnectorFilter.CLOUD_SERVERS) },
                    )
                    ConnectorFilterChip(
                        label = "Data & Sheets",
                        selected = state.selectedFilter == ConnectorFilter.DATA_SHEETS,
                        onClick = { viewModel.selectFilter(ConnectorFilter.DATA_SHEETS) },
                    )
                    ConnectorFilterChip(
                        label = "AI Gateways",
                        selected = state.selectedFilter == ConnectorFilter.AI_GATEWAY,
                        onClick = { viewModel.selectFilter(ConnectorFilter.AI_GATEWAY) },
                    )
                    ConnectorFilterChip(
                        label = "WhatsApp (Evolution)",
                        selected = state.selectedFilter == ConnectorFilter.WHATSAPP,
                        onClick = { viewModel.selectFilter(ConnectorFilter.WHATSAPP) },
                    )
                    ConnectorFilterChip(
                        label = "Model Context Protocol (MCP)",
                        selected = state.selectedFilter == ConnectorFilter.MCP,
                        onClick = { viewModel.selectFilter(ConnectorFilter.MCP) },
                    )
                }
            }

            // --- HERO: SOVEREIGN ECOSYSTEM AUTO-CONNECT ---
            if (state.selectedFilter == ConnectorFilter.ALL) {
                item(key = "card-hub-master-hero") {
                    val hubAccent = VmTheme.colors.success
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, hubAccent.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(hubAccent.copy(alpha = 0.15f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Cloud,
                                        contentDescription = null,
                                        tint = hubAccent,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "⚡ Sovereign Ecosystem: Auto-Connected",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "First-party high-quality integration active • Zero token setup",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = hubAccent.copy(alpha = 0.12f),
                                    border = BorderStroke(1.dp, hubAccent.copy(alpha = 0.3f)),
                                ) {
                                    Text(
                                        text = "🟢 ACTIVE",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = hubAccent,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }

                            // Ecosystem Fleet status indicators
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(
                                        text = "🧠 X-Brain (Hub)",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "${state.hubProjectCount ?: 0} Portfolios · ${state.hubTaskCount ?: 0} Tasks",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Column {
                                    Text(
                                        text = "🤖 OmniRoute AI",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "${state.aiModelCount} models · Pro Coding",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Column {
                                    Text(
                                        text = "🖥️ Cloud VPS",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = if (state.vpsConnectionState.isConnected) "🟢 Connected" else state.vpsHost ?: "${state.servers.size} saved",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                VmButton(
                                    text = if (state.isSyncingHub) "Syncing…" else "Sync Workspaces & Keys",
                                    onClick = { viewModel.syncUniversalHubProjects() },
                                    loading = state.isSyncingHub,
                                    enabled = !state.isSyncingHub,
                                    style = VmButtonStyle.Primary,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = { heroAdvancedExpanded = !heroAdvancedExpanded },
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text(if (heroAdvancedExpanded) "Hide" else "Configure")
                                }
                            }

                            AnimatedVisibility(
                                visible = heroAdvancedExpanded,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                HubOverrideFields(
                                    hubBaseUrlDraft = hubBaseUrlDraft,
                                    onHubBaseUrlChange = { hubBaseUrlDraft = it },
                                    hubKeyDraft = hubKeyDraft,
                                    onHubKeyChange = { hubKeyDraft = it },
                                    isSyncingHub = state.isSyncingHub,
                                    onApplyCustomKey = { viewModel.pairHubKey(hubKeyDraft, hubBaseUrlDraft) },
                                    onResetDefault = {
                                        viewModel.unpairHub()
                                        hubKeyDraft = ""
                                    },
                                )
                            }

                            state.hubStatusMessage?.let { msg ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(10.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 1. GitHub Integration (Git & VCS)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.GIT_VCS) {
                item(key = "card-github") {
                    ModernConnectorCard(
                        icon = Icons.Default.Code,
                        iconTint = Color(0xFF9C27B0),
                        title = "GitHub",
                        category = "Version Control & Codespaces",
                        status = if (state.hasGithubToken) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = when {
                            state.isTestingGithub -> "Validating…"
                            state.hasGithubToken -> state.githubRepoCount?.let { "$it repos" } ?: "Connected"
                            else -> "Unlinked"
                        },
                        description = "Sync repositories, browse file trees, clone workspaces, and launch GitHub Codespaces directly.",
                        tags = listOf("repo", "read:user", "OAuth/PAT", "REST v3"),
                        isExpanded = githubExpanded,
                        onToggleExpand = { githubExpanded = !githubExpanded },
                        statusMessage = state.githubStatusMessage,
                        primaryActionText = if (state.hasGithubToken) "Configure" else "Connect Account",
                        onPrimaryAction = { githubExpanded = !githubExpanded },
                        secondaryActionText = if (state.hasGithubToken) "Test Link" else null,
                        onSecondaryAction = { viewModel.testGitHub() },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                "1-Click Token Connection",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Authenticate with a GitHub Personal Access Token. Tap 'Get Token' to open GitHub with the exact permissions pre-selected.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            VmSecretField(
                                value = githubTokenDraft,
                                onValueChange = { githubTokenDraft = it },
                                label = "Personal Access Token (ghp_…)",
                                showPasteButton = true,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                VmButton(
                                    text = if (state.isTestingGithub) "Saving…" else "Save & Connect",
                                    onClick = {
                                        viewModel.saveGitHubToken(githubTokenDraft)
                                        githubTokenDraft = ""
                                    },
                                    enabled = githubTokenDraft.isNotBlank() && !state.isTestingGithub,
                                    style = VmButtonStyle.Primary,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = {
                                        openUrl("https://github.com/settings/tokens/new?scopes=repo,read:user&description=X-codes%20Android")
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Get Token", style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            if (state.hasGithubToken) {
                                OutlinedButton(
                                    onClick = onOpenGitHubSettings,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text("Advanced GitHub Settings")
                                }
                                OutlinedButton(
                                    onClick = { viewModel.clearGitHubToken() },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text("Disconnect GitHub Account", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }

            // 2. VPS SSH Remote Runner (Cloud & Servers)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.CLOUD_SERVERS) {
                item(key = "card-vps") {
                    ModernConnectorCard(
                        icon = Icons.Default.Terminal,
                        iconTint = Color(0xFF00897B),
                        title = "Linux VPS Servers",
                        category = "SSH Remote Compute & Execution",
                        status = if (state.servers.isNotEmpty()) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = if (state.servers.isNotEmpty()) "${state.servers.size} server${if (state.servers.size > 1) "s" else ""}" else "No servers",
                        description = "Direct terminal shells, background command runner, file browser, and agent subprocess execution on your servers.",
                        tags = listOf("SSH-2.0", "ed25519", "PTY Terminal", "Remote Docker/Gradle"),
                        isExpanded = false,
                        onToggleExpand = onOpenServers,
                        primaryActionText = if (state.servers.isNotEmpty()) "Manage Servers" else "Add Server",
                        onPrimaryAction = onOpenServers,
                    ) {
                        // Expandable body not needed since onToggleExpand directly opens servers management
                    }
                }
            }

            // 3. VM Project Hub (X-Brain Universal Portfolio & Tasks)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.CLOUD_SERVERS) {
                item(key = "card-vm-hub") {
                    ModernConnectorCard(
                        icon = Icons.Default.Cloud,
                        iconTint = Color(0xFF0288D1),
                        title = "VM Project Hub (X-Brain)",
                        category = "Universal Workspace & Kanban Sync",
                        status = VmStatus.CONNECTED,
                        statusText = if (state.hasHubKey) {
                            val projPart = state.hubProjectCount?.let { "$it workspaces" } ?: "Auto-Connected"
                            val vpsPart = if (state.vpsConnectionState.isConnected) " · VPS Live" else ""
                            "$projPart$vpsPart"
                        } else {
                            "Auto-Connected"
                        },
                        description = "Sovereign cloud integration with vmstudio.digital. Synchronizes universal workspaces, Kanban sprint tasks, credentials, and VPS with zero manual token configuration.",
                        tags = listOf("🟢 Auto-Connected", "Universal Portfolios", "VPS Sync", "Kanban Tasks"),
                        isExpanded = hubExpanded,
                        onToggleExpand = { hubExpanded = !hubExpanded },
                        statusMessage = state.hubStatusMessage,
                        primaryActionText = if (state.isSyncingHub) "Syncing Workspaces…" else "Sync Workspaces & Tasks",
                        onPrimaryAction = { viewModel.syncUniversalHubProjects() },
                        secondaryActionText = "Sync Credentials",
                        onSecondaryAction = { viewModel.syncCredentialsFromHub() },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(1.dp, VmTheme.colors.success.copy(alpha = 0.3f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = VmTheme.colors.success,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = "Sovereign Ecosystem Handshake Active",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                    val domain = state.hubBaseUrl.removePrefix("https://").removePrefix("http://").substringBefore("/")
                                    Text(
                                        text = "Hub: $domain · Workspaces: ${state.hubProjectCount ?: 0} · Tasks: ${state.hubTaskCount ?: 0}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "Standard first-party companion pairing is active out of the box. No manual token required.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            // VPS Cloud Connectivity status & 1-tap action
                            HorizontalDivider(modifier = Modifier.padding(vertical = spacing.xs))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Cloud VPS Connectivity",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = if (state.vpsConnectionState.isConnected) {
                                            "Connected to ${state.vpsHost ?: "VM Studio VPS"} · Terminal & Workspaces ready"
                                        } else if (state.isConnectingVps) {
                                            "Establishing SSH connection to VPS…"
                                        } else {
                                            "Auto-connects on launch so you don't have to connect each time"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (state.vpsConnectionState.isConnected) {
                                    VmButton(
                                        text = "Disconnect",
                                        onClick = viewModel::disconnectHubVps,
                                        style = VmButtonStyle.Secondary,
                                    )
                                } else {
                                    VmButton(
                                        text = if (state.isConnectingVps) "Connecting…" else "Connect VPS",
                                        onClick = viewModel::connectHubVps,
                                        loading = state.isConnectingVps,
                                        style = VmButtonStyle.Primary,
                                    )
                                }
                            }

                            // Advanced override accordion
                            HorizontalDivider(modifier = Modifier.padding(vertical = spacing.xs))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { hubCustomServerExpanded = !hubCustomServerExpanded }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Advanced: Custom Server or Master Key Override",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Icon(
                                    imageVector = if (hubCustomServerExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            AnimatedVisibility(
                                visible = hubCustomServerExpanded,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                HubOverrideFields(
                                    hubBaseUrlDraft = hubBaseUrlDraft,
                                    onHubBaseUrlChange = { hubBaseUrlDraft = it },
                                    hubKeyDraft = hubKeyDraft,
                                    onHubKeyChange = { hubKeyDraft = it },
                                    isSyncingHub = state.isSyncingHub,
                                    onApplyCustomKey = { viewModel.pairHubKey(hubKeyDraft, hubBaseUrlDraft) },
                                    onResetDefault = {
                                        viewModel.unpairHub()
                                        hubKeyDraft = ""
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // 4. Google Sheets (Data & Sheets)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.DATA_SHEETS) {
                item(key = "card-sheets") {
                    ModernConnectorCard(
                        icon = Icons.Default.TableChart,
                        iconTint = Color(0xFF2E7D32),
                        title = "Google Sheets",
                        category = "Data & Living Knowledge Base",
                        status = if (state.sheetPreviewRows.isNotEmpty() || state.hasSheetsToken) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = if (state.sheetPreviewRows.isNotEmpty()) "${state.sheetPreviewRows.size} rows cached" else if (state.hasSheetsToken) "Google Workspace Live" else "Available",
                        description = "Allows AI agents to read context tables, inspect tracking sheets, and append build logs to Google Spreadsheets.",
                        tags = listOf("Sheets v4", "Cell Ranges", "Table Read/Append", "Live Sync"),
                        isExpanded = sheetsExpanded,
                        onToggleExpand = { sheetsExpanded = !sheetsExpanded },
                        statusMessage = state.sheetStatusMessage,
                        primaryActionText = "Test & Query",
                        onPrimaryAction = { sheetsExpanded = !sheetsExpanded },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                "Query or Inspect Google Sheet",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Enter an OAuth access token or service key with spreadsheet permissions to test queries directly.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            VmSecretField(
                                value = sheetsTokenDraft,
                                onValueChange = { sheetsTokenDraft = it },
                                label = if (state.hasDriveToken) "Google OAuth Token (optional - inherits Google Login)" else "Google OAuth Token / Service Key",
                                showPasteButton = true,
                            )

                            OutlinedTextField(
                                value = sheetsIdDraft,
                                onValueChange = { sheetsIdDraft = it },
                                label = { Text("Spreadsheet ID (from URL)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            OutlinedTextField(
                                value = sheetsRangeDraft,
                                onValueChange = { sheetsRangeDraft = it },
                                label = { Text("Cell Range (e.g. Sheet1!A1:E10)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                VmButton(
                                    text = if (state.hasSheetsToken) "Update Saved Token" else "Save Settings",
                                    onClick = {
                                        viewModel.saveSheetsSettings(sheetsTokenDraft, sheetsIdDraft)
                                    },
                                    enabled = sheetsTokenDraft.isNotBlank() && sheetsIdDraft.isNotBlank(),
                                    style = VmButtonStyle.Primary,
                                    modifier = Modifier.weight(1f),
                                )
                                if (state.hasSheetsToken) {
                                    VmButton(
                                        text = "Forget",
                                        onClick = {
                                            viewModel.clearSheetsSettings()
                                            sheetsTokenDraft = ""
                                            sheetsIdDraft = ""
                                        },
                                        style = VmButtonStyle.Secondary,
                                    )
                                }
                            }

                            VmButton(
                                text = if (state.isTestingSheet) "Querying Sheets API…" else "Run Sheets Query Test",
                                onClick = {
                                    viewModel.testGoogleSheets(sheetsTokenDraft, sheetsIdDraft, sheetsRangeDraft)
                                },
                                enabled = (sheetsTokenDraft.isNotBlank() || state.hasDriveToken) && sheetsIdDraft.isNotBlank() && !state.isTestingSheet,
                                style = VmButtonStyle.Secondary,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            if (state.sheetPreviewRows.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                ) {
                                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("Preview (Top Rows):", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                        state.sheetPreviewRows.forEachIndexed { idx, row ->
                                            Text(
                                                text = "${idx + 1}: ${row.joinToString(" | ")}",
                                                style = VmTheme.code.mono.copy(fontSize = 11.sp),
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4b. Google Gmail
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.DATA_SHEETS) {
                item(key = "card-gmail") {
                    ModernConnectorCard(
                        icon = Icons.AutoMirrored.Filled.Send,
                        iconTint = Color(0xFFD32F2F),
                        title = "Google Gmail",
                        category = "Inbox, Threads & Outreach Automation",
                        status = if (state.gmailUnreadCount != null || state.hasSheetsToken) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = if (state.gmailUnreadCount != null) "${state.gmailUnreadCount} unread" else if (state.hasSheetsToken) "Ready" else "Available",
                        description = "Enables AI agents to search email threads, inspect client inquiries, draft proposals, and send notifications via Gmail API v1.",
                        tags = listOf("Gmail v1", "Inbox Search", "Drafts", "RFC 2822 Send"),
                        isExpanded = gmailExpanded,
                        onToggleExpand = { gmailExpanded = !gmailExpanded },
                        statusMessage = state.gmailStatusMessage,
                        primaryActionText = "Check Inbox",
                        onPrimaryAction = {
                            val tok = state.savedSheetsToken ?: state.savedDriveToken.orEmpty()
                            if (tok.isNotBlank()) {
                                viewModel.testGmailConnection(tok)
                            } else {
                                gmailExpanded = !gmailExpanded
                            }
                        },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                "Gmail Mailbox Automation",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Connect with Google OAuth to enable your AI agents to inspect unread client inquiries, draft replies, and send emails via Gmail API v1.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            VmButton(
                                text = if (state.isTestingGmail) "Checking Inbox…" else "Check Unread Messages",
                                onClick = {
                                    val tok = state.savedSheetsToken ?: state.savedDriveToken.orEmpty()
                                    viewModel.testGmailConnection(tok)
                                },
                                enabled = (state.savedSheetsToken ?: state.savedDriveToken) != null && !state.isTestingGmail,
                                style = VmButtonStyle.Primary,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            // 4c. Google Play Console
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.CLOUD_SERVERS) {
                item(key = "card-playstore") {
                    ModernConnectorCard(
                        icon = Icons.Default.PlayArrow,
                        iconTint = Color(0xFF00C853),
                        title = "Google Play Console",
                        category = "Android Release & CI/CD Rollouts",
                        status = if (state.playstoreAppsCount != null) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = if (state.playstoreAppsCount != null) "${state.playstoreAppsCount} Apps Linked" else "Available",
                        description = "Deploy signed AAB bundles directly from GitHub builds to Internal, Alpha, Beta & Production tracks and manage reviews.",
                        tags = listOf("API v3", "AAB Bundles", "Tracks & Rollouts", "Reviews & Replies"),
                        isExpanded = playstoreExpanded,
                        onToggleExpand = { playstoreExpanded = !playstoreExpanded },
                        statusMessage = state.playstoreStatusMessage,
                        primaryActionText = "Inspect Tracks",
                        onPrimaryAction = {
                            viewModel.testPlaystoreConnection()
                        },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                "Play Console Automation Pipeline",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Seamlessly integrated with X-Brain and GitHub Actions: build APK for Apps Hub, generate release AAB bundles, and publish rollouts directly to Google Play Store tracks.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            VmButton(
                                text = if (state.isTestingPlaystore) "Inspecting Tracks…" else "Test Play Console Connection",
                                onClick = { viewModel.testPlaystoreConnection() },
                                enabled = !state.isTestingPlaystore,
                                style = VmButtonStyle.Primary,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            // 5. Google Drive & Docs (Cloud Backups & File Browser)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.DATA_SHEETS) {
                item(key = "card-drive") {
                    ModernConnectorCard(
                        icon = Icons.Default.Storage,
                        iconTint = Color(0xFFF57C00),
                        title = "Google Drive & Docs",
                        category = "Drive Storage, Docs & Sheet Intelligence",
                        status = if (state.driveFiles.isNotEmpty() || state.driveBackups.isNotEmpty() || state.hasDriveToken) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = if (state.driveFiles.isNotEmpty()) "${state.driveFiles.size} items" else if (state.driveBackups.isNotEmpty()) "${state.driveBackups.size} archives" else if (state.hasDriveToken) "Connected" else "Ready",
                        description = "Browse cloud folders, inspect Google Docs & Sheets, and automate VPS project archives directly to Google Drive.",
                        tags = listOf("Drive v3", "Docs & Sheets", "Folder Explorer", "Cloud Vault"),
                        isExpanded = driveExpanded,
                        onToggleExpand = { driveExpanded = !driveExpanded },
                        statusMessage = state.driveStatusMessage,
                        primaryActionText = if (state.isBrowsingDrive) "Hide Browser" else "Browse Drive & Docs",
                        onPrimaryAction = {
                            driveExpanded = true
                            viewModel.toggleDriveBrowser()
                        },
                        secondaryActionText = if (state.isBackingUpDrive) "Backing up…" else "Sync Backups",
                        onSecondaryAction = {
                            driveExpanded = true
                            viewModel.refreshDriveBackups(driveTokenDraft)
                        },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                "Google Drive account access",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Connect with Google to browse and read all Drive files and create backups. This grants full Drive access; you can revoke it in your Google Account settings.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            VmButton(
                                text = if (state.hasDriveToken) "Reconnect Google Drive" else "Connect Google Drive",
                                onClick = { openUrl(viewModel.googleDriveAuthorizationUrl()) },
                                style = VmButtonStyle.Primary,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "Or use an existing short-lived access token:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            VmSecretField(
                                value = driveTokenDraft,
                                onValueChange = { driveTokenDraft = it },
                                label = "Temporary Google Drive access token",
                                showPasteButton = true,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                VmButton(
                                    text = if (state.hasDriveToken) "Update Token" else "Save Token",
                                    onClick = { viewModel.saveDriveToken(driveTokenDraft) },
                                    enabled = driveTokenDraft.isNotBlank(),
                                    style = VmButtonStyle.Primary,
                                    modifier = Modifier.weight(1f),
                                )
                                VmButton(
                                    text = if (state.isBrowsingDrive) "Refresh Folder" else "Open Explorer",
                                    onClick = {
                                        if (!state.isBrowsingDrive) {
                                            viewModel.toggleDriveBrowser()
                                        } else {
                                            viewModel.browseDriveFolder(state.driveBrowserFolderId, state.driveBrowserFolderName)
                                        }
                                    },
                                    enabled = driveTokenDraft.isNotBlank() || state.hasDriveToken,
                                    style = VmButtonStyle.Secondary,
                                    modifier = Modifier.weight(1f),
                                )
                                if (state.hasDriveToken) {
                                    VmButton(
                                        text = "Forget",
                                        onClick = {
                                            viewModel.clearDriveToken()
                                            driveTokenDraft = ""
                                        },
                                        style = VmButtonStyle.Secondary,
                                    )
                                }
                            }

                            // Drive Folder & File Browser UI
                            if (state.isBrowsingDrive) {
                                HorizontalDivider(modifier = Modifier.padding(vertical = spacing.xs))
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        // Browser Header & Breadcrumbs
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Row(
                                                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Folder,
                                                    contentDescription = null,
                                                    tint = Color(0xFFF57C00),
                                                    modifier = Modifier.size(18.dp),
                                                )
                                                Text(
                                                    text = "Drive",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.clickable { viewModel.browseDriveFolder("root", "My Drive") },
                                                )
                                                state.driveFolderBreadcrumbs.filterNot { it.first == "root" }.forEach { crumb ->
                                                    Text("/", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    Text(
                                                        text = crumb.second,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.clickable { viewModel.browseDriveFolder(crumb.first, crumb.second) },
                                                    )
                                                }
                                            }
                                            if (state.driveFolderBreadcrumbs.size > 1) {
                                                IconButton(
                                                    onClick = { viewModel.navigateDriveUp() },
                                                    modifier = Modifier.size(28.dp),
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                                        contentDescription = "Navigate Up",
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            }
                                        }

                                        if (state.isLoadingDriveFiles) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                                horizontalArrangement = Arrangement.Center,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                                Spacer(Modifier.width(8.dp))
                                                Text("Fetching Drive contents…", style = MaterialTheme.typography.bodySmall)
                                            }
                                        } else if (state.driveFiles.isEmpty()) {
                                            Text(
                                                "Folder is empty.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(vertical = 8.dp),
                                            )
                                        } else {
                                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                state.driveFiles.forEach { file ->
                                                    Surface(
                                                        shape = RoundedCornerShape(6.dp),
                                                        color = MaterialTheme.colorScheme.surface,
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .clickable { viewModel.previewDriveFile(file) },
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                                            horizontalArrangement = Arrangement.SpaceBetween,
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            Row(
                                                                modifier = Modifier.weight(1f),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                            ) {
                                                                val icon = when {
                                                                    file.isFolder -> Icons.Default.Folder
                                                                    file.isSheet -> Icons.Default.TableChart
                                                                    file.isDoc -> Icons.Default.Description
                                                                    else -> Icons.Default.Storage
                                                                }
                                                                val iconTint = when {
                                                                    file.isFolder -> Color(0xFFFFA000)
                                                                    file.isSheet -> Color(0xFF0F9D58)
                                                                    file.isDoc -> Color(0xFF4285F4)
                                                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                                                }
                                                                Icon(
                                                                    imageVector = icon,
                                                                    contentDescription = null,
                                                                    tint = iconTint,
                                                                    modifier = Modifier.size(18.dp),
                                                                )
                                                                Column {
                                                                    Text(
                                                                        text = file.name,
                                                                        style = MaterialTheme.typography.bodySmall,
                                                                        fontWeight = FontWeight.Medium,
                                                                        maxLines = 1,
                                                                    )
                                                                    val badgeText = when {
                                                                        file.isFolder -> "Folder"
                                                                        file.isSheet -> "Google Sheet (Auto-CSV)"
                                                                        file.isDoc -> "Google Doc (Plain text)"
                                                                        file.sizeBytes > 0 -> formatByteSize(file.sizeBytes)
                                                                        else -> file.mimeType.substringAfterLast("/")
                                                                    }
                                                                    Text(
                                                                        text = badgeText,
                                                                        style = MaterialTheme.typography.labelSmall,
                                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                    )
                                                                }
                                                            }
                                                            if (file.isFolder) {
                                                                Icon(
                                                                    imageVector = Icons.AutoMirrored.Filled.NavigateNext,
                                                                    contentDescription = "Open Folder",
                                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                    modifier = Modifier.size(16.dp),
                                                                )
                                                            } else {
                                                                Text(
                                                                    "View",
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.primary,
                                                                    fontWeight = FontWeight.SemiBold,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // VPS Backups Section
                            if (state.driveBackups.isNotEmpty()) {
                                Text(
                                    "VPS Cloud Backups",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    state.driveBackups.take(5).forEach { file ->
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                            ) {
                                                Text(file.name, style = VmTheme.code.mono.copy(fontSize = 11.sp), fontWeight = FontWeight.Medium)
                                                Text(formatByteSize(file.sizeBytes), style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 6. VM Studio OmniRoute AI Gateway (AI Gateways)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.AI_GATEWAY) {
                item(key = "card-omniroute") {
                    ModernConnectorCard(
                        icon = Icons.Default.SmartToy,
                        iconTint = Color(0xFF673AB7),
                        title = "OmniRoute AI Gateway",
                        category = "Multi-Model Intelligence & Code Agent",
                        status = VmStatus.CONNECTED,
                        statusText = "${state.aiModelCount} models",
                        description = "Connected to ai.vmstudio.digital with zero-setup sovereign cloud intelligence, multi-tier fallback chains (Claude Sonnet 4.6 & Gemini 3.7 Flash High), and 2,300+ models.",
                        tags = listOf(
                            if (state.hasCustomAiKey) "Custom Key" else "🟢 Sovereign Auto-Connect",
                            "Claude 4.6 & Gemini 3.7",
                            "${state.aiFreeModelCount} Free Models",
                            state.aiLatencyMillis?.let { "${it}ms Ping" } ?: "Low Latency",
                            "Zero Downtime",
                        ),
                        isExpanded = aiExpanded,
                        onToggleExpand = { aiExpanded = !aiExpanded },
                        statusMessage = state.aiStatusMessage,
                        primaryActionText = if (state.isTestingAi) "Testing…" else "Test Gateway Ping",
                        onPrimaryAction = { viewModel.testAiGateway() },
                        secondaryActionText = if (state.hasCustomAiKey) "Custom Key Active" else "Advanced Settings",
                        onSecondaryAction = { aiExpanded = !aiExpanded },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(1.dp, Color(0xFF673AB7).copy(alpha = 0.3f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = VmTheme.colors.success,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = "Sovereign AI Gateway Active",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                    Text(
                                        text = "Gateway: https://ai.vmstudio.digital/v1 · ${state.aiModelCount} Models",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "Multi-tier zero-downtime routing: Claude Sonnet 4.6 → Gemini 3.7 Flash High → Codestral → Gemini Pro Agent.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            // Collapsible custom key override accordion
                            HorizontalDivider(modifier = Modifier.padding(vertical = spacing.xs))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { aiCustomKeyExpanded = !aiCustomKeyExpanded }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (state.hasCustomAiKey) "Custom API Key (Active)" else "Advanced: Override with Custom API Key",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Icon(
                                    imageVector = if (aiCustomKeyExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            AnimatedVisibility(
                                visible = aiCustomKeyExpanded,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = if (state.hasCustomAiKey) {
                                            "Custom API key active (encrypted in Android Keystore)."
                                        } else {
                                            "Optional: Enter your own OpenRouter, Groq, or custom OmniRoute key if you want to bypass default routing."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )

                                    VmSecretField(
                                        value = aiKeyDraft,
                                        onValueChange = { aiKeyDraft = it },
                                        label = "Custom API Key (OpenRouter / Groq / OmniRoute)",
                                        showPasteButton = true,
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        VmButton(
                                            text = "Save Key",
                                            onClick = {
                                                viewModel.saveCustomAiKey(aiKeyDraft)
                                                aiKeyDraft = ""
                                            },
                                            enabled = aiKeyDraft.isNotBlank(),
                                            style = VmButtonStyle.Primary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        OutlinedButton(
                                            onClick = { openUrl("https://openrouter.ai/keys") },
                                            shape = RoundedCornerShape(8.dp),
                                        ) {
                                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("OpenRouter", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }

                                    if (state.hasCustomAiKey) {
                                        OutlinedButton(
                                            onClick = { viewModel.clearCustomAiKey() },
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(8.dp),
                                        ) {
                                            Text("Revert to Built-in Sovereign Cloud Key", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 7. WhatsApp & Evolution API (Messaging & Remote Control)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.WHATSAPP) {
                item(key = "card-whatsapp") {
                    ModernConnectorCard(
                        icon = Icons.Default.SmartToy,
                        iconTint = Color(0xFF25D366),
                        title = "WhatsApp (Evolution API)",
                        category = "Messaging, APK Dispatch & Remote AI",
                        status = when {
                            state.evolutionApiConnected == true -> VmStatus.CONNECTED
                            state.hasEvolutionApiKey -> VmStatus.CONNECTED
                            else -> VmStatus.IDLE
                        },
                        statusText = when {
                            state.isTestingEvolutionApi -> "Checking…"
                            state.evolutionApiConnected == true -> "Connected"
                            state.hasEvolutionApiKey -> "Configured"
                            else -> "Setup Needed"
                        },
                        description = "Dispatch release APKs, receive build completion alerts, and trigger agent coding workflows via WhatsApp.",
                        tags = listOf("WhatsApp", "Evolution API", "Webhook", "APK Dispatch"),
                        isExpanded = evolutionExpanded,
                        onToggleExpand = { evolutionExpanded = !evolutionExpanded },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(spacing.md),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                text = "Connect your WhatsApp via Evolution API (wa.vmstudio.digital) to dispatch APKs to your phone and receive instant build notifications.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            OutlinedTextField(
                                value = evolutionBaseUrlDraft,
                                onValueChange = { evolutionBaseUrlDraft = it },
                                label = { Text("Evolution API Host") },
                                placeholder = { Text("https://wa.vmstudio.digital") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                            ) {
                                OutlinedTextField(
                                    value = evolutionInstanceDraft,
                                    onValueChange = { evolutionInstanceDraft = it },
                                    label = { Text("Instance Name") },
                                    placeholder = { Text("main") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = evolutionRecipientDraft,
                                    onValueChange = { evolutionRecipientDraft = it },
                                    label = { Text("WhatsApp Number") },
                                    placeholder = { Text("91xxxxxxxxxx") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            VmSecretField(
                                value = evolutionApiKeyDraft,
                                onValueChange = { evolutionApiKeyDraft = it },
                                label = "Evolution API Key",
                                placeholder = "Paste apikey from wa.vmstudio.digital",
                                showPasteButton = true,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Build & Agent Alerts",
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    )
                                    Text(
                                        text = "Ping WhatsApp when APK builds or tasks complete",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                androidx.compose.material3.Switch(
                                    checked = evolutionNotificationsDraft,
                                    onCheckedChange = { evolutionNotificationsDraft = it },
                                )
                            }

                            if (!state.evolutionApiStatusMessage.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = state.evolutionApiStatusMessage.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (state.evolutionApiConnected == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(spacing.sm),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                            ) {
                                VmButton(
                                    text = "Save Settings",
                                    onClick = {
                                        viewModel.saveEvolutionApiSettings(
                                            baseUrl = evolutionBaseUrlDraft,
                                            instance = evolutionInstanceDraft,
                                            apiKey = evolutionApiKeyDraft,
                                            recipientNumber = evolutionRecipientDraft,
                                            notificationsEnabled = evolutionNotificationsDraft,
                                        )
                                    },
                                    style = VmButtonStyle.Primary,
                                    modifier = Modifier.weight(1f),
                                )
                                VmButton(
                                    text = if (state.isTestingEvolutionApi) "Testing…" else "Test Connection",
                                    onClick = {
                                        viewModel.testEvolutionApiConnection(
                                            baseUrl = evolutionBaseUrlDraft,
                                            instance = evolutionInstanceDraft,
                                            apiKey = evolutionApiKeyDraft,
                                            recipientNumber = evolutionRecipientDraft,
                                        )
                                    },
                                    enabled = !state.isTestingEvolutionApi && evolutionApiKeyDraft.isNotBlank(),
                                    style = VmButtonStyle.Secondary,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            // 8. Model Context Protocol (MCP) (Universal Apps, WordPress, Databases & Project Tools)
            if (state.selectedFilter == ConnectorFilter.ALL || state.selectedFilter == ConnectorFilter.MCP) {
                item(key = "card-mcp") {
                    val activeMcpCount = state.mcpServers.count { it.isEnabled }
                    ModernConnectorCard(
                        icon = Icons.Default.Extension,
                        iconTint = Color(0xFFFF5722),
                        title = "Model Context Protocol (MCP)",
                        category = "Universal App, WordPress & Project Tools",
                        status = if (activeMcpCount > 0) VmStatus.CONNECTED else VmStatus.IDLE,
                        statusText = when {
                            state.isTestingMcp -> "Testing…"
                            state.mcpServers.isNotEmpty() -> "$activeMcpCount active server${if (activeMcpCount > 1) "s" else ""}"
                            else -> "Ready to Connect"
                        },
                        description = "Connect any app, WordPress site, database, or API via Model Context Protocol (MCP). The AI agent discovers advertised tools and executes actions or writes code in your project.",
                        tags = listOf("JSON-RPC 2.0", "WordPress MCP", "tools/list", "tools/call", "Project-Scoped"),
                        isExpanded = mcpExpanded,
                        onToggleExpand = { mcpExpanded = !mcpExpanded },
                        statusMessage = state.mcpStatusMessage,
                        primaryActionText = if (mcpExpanded) "Collapse" else "Configure MCP",
                        onPrimaryAction = { mcpExpanded = !mcpExpanded },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            Text(
                                "Connected MCP Servers & Bridges",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Configure Model Context Protocol endpoints. Once connected, OmniRoute AI can list tools and execute remote actions or inspect resources directly in your workspace.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            // Quick Add Presets Row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        mcpIsAddingWp = !mcpIsAddingWp
                                        if (mcpIsAddingWp) mcpIsAddingCustom = false
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("WordPress MCP", style = MaterialTheme.typography.labelSmall)
                                }

                                OutlinedButton(
                                    onClick = {
                                        mcpIsAddingCustom = !mcpIsAddingCustom
                                        if (mcpIsAddingCustom) mcpIsAddingWp = false
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Custom MCP Server", style = MaterialTheme.typography.labelSmall)
                                }
                            }

                            // WordPress MCP Preset Form
                            AnimatedVisibility(
                                visible = mcpIsAddingWp,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.dp, Color(0xFF21759B).copy(alpha = 0.5f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            "Connect WordPress Site via MCP",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF21759B),
                                        )
                                        Text(
                                            "Point to your WordPress URL. If you have an MCP plugin or VM companion installed, X-Codes will automatically bind its tools to your project.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )

                                        OutlinedTextField(
                                            value = wpUrlDraft,
                                            onValueChange = { wpUrlDraft = it },
                                            label = { Text("WordPress Site URL (https://my-blog.com)") },
                                            placeholder = { Text("https://mathnotes.courses or https://vmstudio.digital") },
                                            singleLine = true,
                                            trailingIcon = {
                                                IconButton(onClick = {
                                                    clipboardManager.getText()?.text?.let { wpUrlDraft = it.trim() }
                                                }) {
                                                    Icon(Icons.Default.ContentPaste, contentDescription = "Paste URL")
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        )

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            ConnectorFilterChip(
                                                selected = wpUrlDraft.contains("mathnotes.courses", ignoreCase = true),
                                                onClick = { wpUrlDraft = "https://mathnotes.courses" },
                                                label = "mathnotes.courses",
                                            )
                                            ConnectorFilterChip(
                                                selected = wpUrlDraft.contains("vmstudio.digital", ignoreCase = true),
                                                onClick = { wpUrlDraft = "https://vmstudio.digital" },
                                                label = "vmstudio.digital",
                                            )
                                        }

                                        VmSecretField(
                                            value = wpKeyDraft,
                                            onValueChange = { wpKeyDraft = it },
                                            label = "API Key / Application Password (optional)",
                                            showPasteButton = true,
                                        )

                                        OutlinedTextField(
                                            value = wpProjectPathDraft,
                                            onValueChange = { wpProjectPathDraft = it },
                                            label = { Text("Target Project Path (optional, e.g. wp-content/themes)") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )

                                        VmButton(
                                            text = "Save & Connect WordPress MCP",
                                            onClick = {
                                                if (wpUrlDraft.isNotBlank()) {
                                                    viewModel.addWordPressMcpPreset(
                                                        siteUrl = wpUrlDraft,
                                                        apiKey = wpKeyDraft.ifBlank { null },
                                                        projectPath = wpProjectPathDraft.ifBlank { null },
                                                    )
                                                    wpUrlDraft = ""
                                                    wpKeyDraft = ""
                                                    wpProjectPathDraft = ""
                                                    mcpIsAddingWp = false
                                                }
                                            },
                                            enabled = wpUrlDraft.isNotBlank() && !state.isTestingMcp,
                                            style = VmButtonStyle.Primary,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }

                            // Custom MCP Server Form
                            AnimatedVisibility(
                                visible = mcpIsAddingCustom,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.dp, Color(0xFFFF5722).copy(alpha = 0.5f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            "Add Custom Model Context Protocol Server",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFFFF5722),
                                        )

                                        OutlinedTextField(
                                            value = mcpNameDraft,
                                            onValueChange = { mcpNameDraft = it },
                                            label = { Text("Server Name (e.g. Production Database)") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )

                                        McpProtocolTypeSelector(
                                            selectedType = mcpTypeDraft,
                                            onSelectType = { mcpTypeDraft = it },
                                        )

                                        OutlinedTextField(
                                            value = mcpUrlDraft,
                                            onValueChange = { mcpUrlDraft = it },
                                            label = { Text("MCP Endpoint URL (JSON-RPC or SSE endpoint)") },
                                            placeholder = { Text("https://mcp.example.com/api") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )

                                        VmSecretField(
                                            value = mcpApiKeyDraft,
                                            onValueChange = { mcpApiKeyDraft = it },
                                            label = "Bearer Token / API Key (optional)",
                                            showPasteButton = true,
                                        )

                                        OutlinedTextField(
                                            value = mcpProjectPathDraft,
                                            onValueChange = { mcpProjectPathDraft = it },
                                            label = { Text("Scope to Project Path (optional)") },
                                            placeholder = { Text("Leave blank for all projects") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )

                                        VmButton(
                                            text = "Save MCP Server",
                                            onClick = {
                                                if (mcpNameDraft.isNotBlank() && mcpUrlDraft.isNotBlank()) {
                                                    viewModel.saveMcpServer(
                                                        name = mcpNameDraft,
                                                        endpointUrl = mcpUrlDraft,
                                                        apiKey = mcpApiKeyDraft.ifBlank { null },
                                                        serverType = mcpTypeDraft,
                                                        projectPath = mcpProjectPathDraft.ifBlank { null },
                                                    )
                                                    mcpNameDraft = ""
                                                    mcpUrlDraft = ""
                                                    mcpApiKeyDraft = ""
                                                    mcpProjectPathDraft = ""
                                                    mcpIsAddingCustom = false
                                                }
                                            },
                                            enabled = mcpNameDraft.isNotBlank() && mcpUrlDraft.isNotBlank() && !state.isTestingMcp,
                                            style = VmButtonStyle.Primary,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )

                            // Top Curated Connectors (Claude-Style Catalog)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Top connectors",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    ) {
                                        Text(
                                            text = "${CuratedConnectorsCatalog.TOP_10.size}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = "Model Context Protocol",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }

                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CuratedConnectorsCatalog.TOP_10.forEach { connector ->
                                    val isConnected = state.mcpServers.any { server ->
                                        server.name.contains(connector.name, ignoreCase = true) ||
                                            (connector.defaultEndpointUrl.isNotBlank() &&
                                                server.endpointUrl.contains(connector.defaultEndpointUrl.trimEnd('/'), ignoreCase = true))
                                    }
                                    CuratedConnectorItem(
                                        connector = connector,
                                        isConnected = isConnected,
                                        onConnect = {
                                            if (connector.requiresApiKey) {
                                                curatedDialogConnector = connector
                                                curatedApiKeyDraft = ""
                                                curatedEndpointDraft = connector.defaultEndpointUrl
                                            } else {
                                                viewModel.addCuratedConnector(connector)
                                            }
                                        },
                                    )
                                }
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )

                            // Configured Servers List
                            if (state.mcpServers.isEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        "No MCP servers configured yet. Add your WordPress site or a custom MCP server above to enable remote tools.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            } else {
                                state.mcpServers.forEach { server ->
                                    val discovered = state.mcpDiscoveredTools[server.id]
                                    ConfiguredMcpServerItem(
                                        server = server,
                                        discovered = discovered,
                                        isTesting = state.isTestingMcp,
                                        onToggle = { viewModel.toggleMcpServer(server.id, it) },
                                        onDelete = { viewModel.deleteMcpServer(server.id) },
                                        onTest = { viewModel.testMcpServer(server) },
                                        onEdit = { editingMcpServer = server },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Document / Sheet Content Preview Dialog
    val previewFile = state.drivePreviewFile
    if (previewFile != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissDrivePreview() },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val icon = when {
                        previewFile.isSheet -> Icons.Default.TableChart
                        previewFile.isDoc -> Icons.Default.Description
                        else -> Icons.Default.Storage
                    }
                    val iconTint = when {
                        previewFile.isSheet -> Color(0xFF0F9D58)
                        previewFile.isDoc -> Color(0xFF4285F4)
                        else -> MaterialTheme.colorScheme.primary
                    }
                    Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
                    Text(
                        text = previewFile.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val typeLabel = when {
                        previewFile.isSheet -> "Google Sheet (Exported as CSV)"
                        previewFile.isDoc -> "Google Doc (Exported as Plain Text)"
                        else -> "File (${previewFile.mimeType})"
                    }
                    Text(
                        text = typeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )

                    if (state.isLoadingDrivePreview) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Loading content from Google Drive…", style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 350.dp),
                        ) {
                            SelectionContainer {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp)
                                        .verticalScroll(rememberScrollState()),
                                ) {
                                    Text(
                                        text = state.drivePreviewContent ?: "No content available.",
                                        style = VmTheme.code.mono.copy(fontSize = 11.sp),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!state.drivePreviewContent.isNullOrBlank()) {
                        TextButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(state.drivePreviewContent.orEmpty()))
                                Toast.makeText(context, "Copied content to clipboard", Toast.LENGTH_SHORT).show()
                            },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Copy")
                        }
                    }
                    TextButton(onClick = { viewModel.dismissDrivePreview() }) {
                        Text("Close")
                    }
                }
            },
        )
    }

    // Curated Connector Setup Dialog
    curatedDialogConnector?.let { connector ->
        AlertDialog(
            onDismissRequest = { curatedDialogConnector = null },
            icon = {
                Icon(
                    imageVector = Icons.Default.Extension,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            title = {
                Text(
                    text = "Connect ${connector.name}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = connector.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = curatedEndpointDraft,
                        onValueChange = { curatedEndpointDraft = it },
                        label = { Text("MCP Endpoint / Gateway URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    VmSecretField(
                        value = curatedApiKeyDraft,
                        onValueChange = { curatedApiKeyDraft = it },
                        label = connector.apiKeyPlaceholder,
                        showPasteButton = true,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.addCuratedConnector(
                            curated = connector,
                            apiKey = curatedApiKeyDraft.ifBlank { null },
                            customEndpointUrl = curatedEndpointDraft.ifBlank { connector.defaultEndpointUrl },
                        )
                        curatedDialogConnector = null
                    },
                ) {
                    Text("Connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { curatedDialogConnector = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    // Edit MCP Server Dialog
    editingMcpServer?.let { server ->
        EditMcpServerDialog(
            server = server,
            isTesting = state.isTestingMcp,
            onDismiss = { editingMcpServer = null },
            onSave = { name, url, apiKey, type, projectPath, enabled ->
                viewModel.saveMcpServer(
                    id = server.id,
                    name = name,
                    endpointUrl = url,
                    apiKey = apiKey,
                    serverType = type,
                    projectPath = projectPath,
                    isEnabled = enabled,
                )
            },
            onTest = { testConfig ->
                viewModel.testMcpServer(testConfig)
            },
            onDelete = {
                viewModel.deleteMcpServer(server.id)
            },
        )
    }
}
